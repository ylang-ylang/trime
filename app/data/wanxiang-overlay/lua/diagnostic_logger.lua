-- diagnostic_logger.lua
-- Pure local, zero-hardcoding, ultra-lightweight JSONL diagnostic logger for Rime
-- (Linux fcitx5-rime + Android Trime compatible: LuaJIT 2.1 & Lua 5.3/5.4/5.5).
--
-- Mounting in wanxiang.custom.yaml:
--   engine/processors/@before 0: lua_processor@*diagnostic_logger*P
--   engine/filters/@after last: lua_filter@*diagnostic_logger*F
--   diagnostic_log:
--     enabled: true
--     max_bytes: 10485760
--     top_k: 5
--     post_bs_window_ms: 10000

local byte = string.byte
local char = string.char
local format = string.format
local gsub = string.gsub
local floor = math.floor
local abs = math.abs
local concat = table.concat
local type = type
local tostring = tostring
local tonumber = tonumber
local pairs = pairs
local pcall = pcall

local K_NOOP = 2
local MAX_KEYS = 128

local KEY_BACKSPACE = 0xff08
local KEY_DELETE = 0xffff
local KEY_KP_DELETE = 0xff9f
local KEY_ESCAPE = 0xff1b
local KEY_RETURN = 0xff0d
local KEY_KP_ENTER = 0xff8d
local KEY_SPACE = 0x20
local KEY_PAGE_UP = 0xff55
local KEY_PAGE_DOWN = 0xff56
local KEY_MINUS = 0x2d
local KEY_EQUAL = 0x3d
local KEY_MOD_MIN = 0xffe1
local KEY_MOD_MAX = 0xffee

local SESSION_PROPERTY = "diagnostic_logger.session_id"
local RERANK_META_PROPERTY = "session_context_reranker.last_rerank"
local DIAG_LOOKUP_PROPERTY = "diag_lookup"
local DIAG_LOOKUP_EXIT_PROPERTY = "diag_lookup_exit"

local sessions = setmetatable({}, { __mode = "v" })
local session_serial = 0
local global_commit_id = 0
local config_logged_key = nil

local DEFAULTS = {
    enabled = false,
    max_bytes = 10485760, -- 10 MiB
    top_k = 5,
    post_bs_window_ms = 10000,
    file_name = "diagnostic.jsonl",
}

------------------------------------------------------------
-- Pure Lua UTF-8 character counter (LuaJIT + Lua 5.3/5.4/5.5)
------------------------------------------------------------
local function utf8_char_count(text)
    if type(text) ~= "string" or text == "" then return 0 end
    local count = 0
    local i = 1
    local n = #text
    while i <= n do
        local b = byte(text, i)
        if b < 0x80 then
            i = i + 1
        elseif b < 0xE0 then
            i = i + 2
        elseif b < 0xF0 then
            i = i + 3
        else
            i = i + 4
        end
        count = count + 1
    end
    return count
end

------------------------------------------------------------
-- Epoch-ms clock anchored to os.time() + rime_api.get_time_ms()
-- (Handles platforms where get_time_ms() is a monotonic uptime clock
--  as well as platforms/tests where get_time_ms() returns Unix epoch ms.)
------------------------------------------------------------
local epoch_base_ms = os.time() * 1000
local monotonic_base_ms = nil

do
    if rime_api and rime_api.get_time_ms then
        local ok, v = pcall(rime_api.get_time_ms)
        if ok and type(v) == "number" and v < 1e12 then
            monotonic_base_ms = v
        end
    end
end

local function default_clock_ms()
    if rime_api and rime_api.get_time_ms then
        local ok, v = pcall(rime_api.get_time_ms)
        if ok and type(v) == "number" then
            if v >= 1e12 then
                return floor(v + 0.5)
            end
            local wall_ms = os.time() * 1000
            if not monotonic_base_ms then
                monotonic_base_ms = v
                epoch_base_ms = wall_ms
                return wall_ms
            end
            local est = epoch_base_ms + (v - monotonic_base_ms)
            if v < monotonic_base_ms or abs(est - wall_ms) >= 2000 then
                epoch_base_ms = wall_ms
                monotonic_base_ms = v
                return wall_ms
            end
            return floor(est + 0.5)
        end
    end
    return os.time() * 1000
end

------------------------------------------------------------
-- Pure Lua JSON encoder (zero deps, LuaJIT & Lua 5.3/5.4/5.5 safe)
------------------------------------------------------------
local JSON_ARRAY_MT = { __json_array = true }

local function as_json_array(t)
    return setmetatable(t or {}, JSON_ARRAY_MT)
end

local ESCAPE_MAP = {
    ['"'] = '\\"',
    ['\\'] = '\\\\',
    ['\b'] = '\\b',
    ['\f'] = '\\f',
    ['\n'] = '\\n',
    ['\r'] = '\\r',
    ['\t'] = '\\t',
}

local function escape_ctrl(c)
    return ESCAPE_MAP[c] or format("\\u%04x", byte(c))
end

local function encode_string(s)
    return '"' .. gsub(s, '[%z\1-\31\\"]', escape_ctrl) .. '"'
end

local function encode_number(n)
    -- Guard NaN / +/-Inf
    if n ~= n or n == math.huge or n == -math.huge then
        return "null"
    end
    if n == floor(n) and abs(n) < 9007199254740992 then
        return format("%.0f", n)
    end
    return format("%.6g", n)
end

local encode_value

local function is_array_table(t)
    local mt = getmetatable(t)
    if mt == JSON_ARRAY_MT then return true end
    local count = 0
    local max_k = 0
    for k, _ in pairs(t) do
        if type(k) ~= "number" or k < 1 or k ~= floor(k) then
            return false
        end
        count = count + 1
        if k > max_k then max_k = k end
    end
    return count > 0 and count == max_k
end

local function encode_object_ordered(obj, key_order)
    local parts = {}
    local seen = {}
    local idx = 0
    if key_order then
        for i = 1, #key_order do
            local k = key_order[i]
            local v = obj[k]
            if v ~= nil then
                seen[k] = true
                idx = idx + 1
                parts[idx] = encode_string(k) .. ":" .. encode_value(v)
            end
        end
    end
    local extra = {}
    local en = 0
    for k, v in pairs(obj) do
        if not seen[k] and type(k) == "string" and v ~= nil then
            en = en + 1
            extra[en] = k
        end
    end
    if en > 1 then
        table.sort(extra)
    end
    for i = 1, en do
        local k = extra[i]
        idx = idx + 1
        parts[idx] = encode_string(k) .. ":" .. encode_value(obj[k])
    end
    return "{" .. concat(parts, ",") .. "}"
end

encode_value = function(v)
    local tv = type(v)
    if tv == "nil" then
        return "null"
    elseif tv == "boolean" then
        return v and "true" or "false"
    elseif tv == "number" then
        return encode_number(v)
    elseif tv == "string" then
        return encode_string(v)
    elseif tv == "table" then
        if is_array_table(v) then
            local parts = {}
            for i = 1, #v do
                parts[i] = encode_value(v[i])
            end
            return "[" .. concat(parts, ",") .. "]"
        end
        return encode_object_ordered(v, nil)
    end
    return "null"
end

local EVENT_KEY_ORDERS = {
    config = {
        "ev", "ts", "engine", "schema", "rime_version", "user_id",
        "dist", "page_size", "top_k", "post_bs_window_ms", "max_bytes",
    },
    commit = {
        "ev", "ts", "id", "engine", "schema", "py", "text", "len",
        "rank", "pg", "page_size", "segments", "type", "trigger",
        "top_k", "preedit_bs", "page_turns", "keys", "keys_truncated",
        "ctx_rerank", "retype_of",
    },
    post_bs = {
        "ev", "ts", "engine", "schema", "cid", "prev_py", "prev_text",
        "prev_len", "bs_count", "del_count", "ctrl_bs_count",
        "first_dt_ms", "dur_ms", "closed_by",
    },
    abort = {
        "ev", "ts", "engine", "schema", "py", "preedit_bs", "page_turns",
        "reason", "top_k", "keys", "keys_truncated",
    },
    lookup = {
        "ev", "ts", "engine", "schema", "app", "py", "mode", "src",
        "matched", "fb", "cnt", "tot", "ph", "mn", "out", "sel",
        "rank", "exit_key",
    },
}

local function encode_event(ev)
    return encode_object_ordered(ev, EVENT_KEY_ORDERS[ev.ev])
end

------------------------------------------------------------
-- Safe Rime Environment & Installation Metadata Readers
------------------------------------------------------------
local function get_user_data_dir()
    if not rime_api or not rime_api.get_user_data_dir then return nil end
    local ok, dir = pcall(rime_api.get_user_data_dir)
    if not ok or type(dir) ~= "string" or dir == "" then return nil end
    return (gsub(dir, "[/\\]+$", ""))
end

local function read_installation_yaml(user_dir)
    local meta = {}
    if not user_dir or user_dir == "" then return meta end
    local ok, fh = pcall(io.open, user_dir .. "/installation.yaml", "r")
    if not ok or not fh then return meta end
    pcall(function()
        for line in fh:lines() do
            local k, v = line:match("^%s*([%w_]+)%s*:%s*(.-)%s*$")
            if k and v and v ~= "" then
                v = gsub(v, "%s+#.*$", "")
                v = gsub(v, '^"(.*)"$', "%1")
                v = gsub(v, "^'(.*)'$", "%1")
                meta[k] = v
            end
        end
    end)
    pcall(fh.close, fh)
    return meta
end

local function get_rime_metadata(user_dir)
    local inst = nil
    local function ensure_inst()
        if not inst then inst = read_installation_yaml(user_dir) end
        return inst
    end

    local rime_ver = nil
    if rime_api and rime_api.get_rime_version then
        local ok, v = pcall(rime_api.get_rime_version)
        if ok and type(v) == "string" and v ~= "" then rime_ver = v end
    end
    if not rime_ver then
        rime_ver = ensure_inst().rime_version or "unknown"
    end

    local user_id = nil
    if rime_api and rime_api.get_user_id then
        local ok, v = pcall(rime_api.get_user_id)
        if ok and type(v) == "string" and v ~= "" and v ~= "unknown" then
            user_id = v
        end
    end
    if not user_id then
        user_id = ensure_inst().installation_id or "unknown"
    end

    local dist = nil
    if rime_api and rime_api.get_distribution_code_name then
        local ok, v = pcall(rime_api.get_distribution_code_name)
        if ok and type(v) == "string" and v ~= "" then dist = v end
    end
    if not dist then
        dist = ensure_inst().distribution_code_name or ""
    end

    return rime_ver, user_id, dist
end

------------------------------------------------------------
-- Config Reader
------------------------------------------------------------
local function read_bool(config, path, fallback)
    if not config or not config.get_bool then return fallback end
    local ok, v = pcall(config.get_bool, config, path)
    if not ok or v == nil then return fallback end
    return v
end

local function read_int(config, path, fallback, lo, hi)
    if not config then return fallback end
    local v = nil
    if config.get_int then
        local ok, iv = pcall(config.get_int, config, path)
        if ok and type(iv) == "number" then v = iv end
    end
    if v == nil and config.get_double then
        local ok, dv = pcall(config.get_double, config, path)
        if ok and type(dv) == "number" then v = dv end
    end
    if v == nil then return fallback end
    v = floor(v + 0.5)
    if lo and v < lo then v = lo end
    if hi and v > hi then v = hi end
    return v
end

local function read_string(config, path, fallback)
    if not config or not config.get_string then return fallback end
    local ok, v = pcall(config.get_string, config, path)
    if not ok or type(v) ~= "string" or v == "" then return fallback end
    return v
end

local function load_config(config, schema)
    local cfg = {}
    for k, v in pairs(DEFAULTS) do
        cfg[k] = v
    end
    cfg.page_size = 7
    if schema and type(schema.page_size) == "number" and schema.page_size > 0 then
        cfg.page_size = floor(schema.page_size)
    end
    if not config then return cfg end

    cfg.enabled = read_bool(config, "diagnostic_log/enabled", DEFAULTS.enabled)
    cfg.max_bytes = read_int(config, "diagnostic_log/max_bytes", DEFAULTS.max_bytes, 4096, 104857600)
    cfg.top_k = read_int(config, "diagnostic_log/top_k", DEFAULTS.top_k, 1, 20)
    cfg.post_bs_window_ms = read_int(config, "diagnostic_log/post_bs_window_ms", DEFAULTS.post_bs_window_ms, 500, 60000)
    cfg.file_name = read_string(config, "diagnostic_log/file_name", DEFAULTS.file_name)
    local ps = read_int(config, "menu/page_size", cfg.page_size, 1, 20)
    if ps then cfg.page_size = ps end
    return cfg
end

------------------------------------------------------------
-- Fail-Safe JSONL File Writer with Size Rotation
------------------------------------------------------------
local function write_line_safe(path, max_bytes, line)
    if not path or path == "" then return false end
    local ok = pcall(function()
        local f = io.open(path, "a")
        if not f then return end
        local cur_size = f:seek("end") or 0
        local payload = line .. "\n"
        if max_bytes and max_bytes > 0 and cur_size > 0 and (cur_size + #payload) > max_bytes then
            f:close()
            local rotated = path .. ".1"
            pcall(os.remove, rotated)
            pcall(os.rename, path, rotated)
            f = io.open(path, "a")
            if not f then return end
        end
        f:write(payload)
        f:flush()
        f:close()
    end)
    return ok
end

------------------------------------------------------------
-- Key & Candidate Helpers
------------------------------------------------------------
local function key_has_mod(key)
    local ctrl, alt, super, shift = false, false, false, false
    if key.ctrl and key.alt and key.super and key.shift then
        ctrl = key:ctrl() == true
        alt = key:alt() == true
        super = key:super() == true
        shift = key:shift() == true
    else
        local mods = key.modifier or 0
        -- X11 modifier masks: Shift=1, Lock=2, Control=4, Alt/Mod1=8, Mod4/Super=64
        shift = (floor(mods / 1) % 2) == 1
        ctrl = (floor(mods / 4) % 2) == 1
        alt = (floor(mods / 8) % 2) == 1
        super = (floor(mods / 64) % 2) == 1
    end
    return ctrl, alt, super, shift
end

local function key_repr(key, ctrl, alt, super)
    if key.repr then
        local ok, r = pcall(key.repr, key)
        if ok and type(r) == "string" and r ~= "" then
            return r
        end
    end
    local code = key.keycode or 0
    local name
    if code == KEY_BACKSPACE then name = "BackSpace"
    elseif code == KEY_DELETE or code == KEY_KP_DELETE then name = "Delete"
    elseif code == KEY_ESCAPE then name = "Escape"
    elseif code == KEY_RETURN or code == KEY_KP_ENTER then name = "Return"
    elseif code == KEY_SPACE then name = "space"
    elseif code == KEY_PAGE_UP then name = "Page_Up"
    elseif code == KEY_PAGE_DOWN then name = "Page_Down"
    elseif code >= 0x21 and code <= 0x7e then name = char(code)
    else name = format("0x%x", code)
    end
    local prefix = ""
    if ctrl then prefix = prefix .. "Control+" end
    if alt then prefix = prefix .. "Alt+" end
    if super then prefix = prefix .. "Super+" end
    return prefix .. name
end

local function is_printable_starter(code, ctrl, alt, super)
    if ctrl or alt or super then return false end
    -- Lower/upper ASCII letters, slash, backtick (Rime Wanxiang normal/command prefixes)
    return (code >= 0x61 and code <= 0x7a)
        or (code >= 0x41 and code <= 0x5a)
        or code == 0x2f -- '/'
        or code == 0x60 -- '`'
end

local function infer_trigger(last_key_code, last_key_repr, py, text)
    if last_key_code == KEY_SPACE then return "space" end
    if last_key_code == KEY_RETURN or last_key_code == KEY_KP_ENTER then
        if py ~= "" and text == py then return "enter_raw" end
        return "enter"
    end
    if last_key_code and last_key_code >= 0x30 and last_key_code <= 0x39 then
        return "digit"
    end
    if last_key_repr and last_key_repr:match("^KP_[0-9]$") then
        return "digit"
    end
    if last_key_code and ((last_key_code >= 0x21 and last_key_code <= 0x2f)
        or (last_key_code >= 0x3a and last_key_code <= 0x40)
        or (last_key_code >= 0x5b and last_key_code <= 0x60)
        or (last_key_code >= 0x7b and last_key_code <= 0x7e))
    then
        return "punct"
    end
    return "auto"
end

local function candidate_type(cand)
    if not cand then return "" end
    local t = cand.type or ""
    if (t == "" or t == "shadow" or t == "uniquified") and cand.get_genuine then
        local ok, g = pcall(cand.get_genuine, cand)
        if ok and g and g.type and g.type ~= "" then
            t = g.type
        end
    end
    return t
end

-- Fast ASCII English candidate check (zero allocation, rejects CJK on byte #1).
local function is_ascii_english_text(s)
    if type(s) ~= "string" or s == "" then return false end
    local letters = 0
    for i = 1, #s do
        local b = byte(s, i)
        if b >= 0x80 then
            return false
        elseif (b >= 65 and b <= 90) or (b >= 97 and b <= 122) then
            letters = letters + 1
        elseif not (b == 32 or b == 39 or b == 45 or b == 46 or b == 95 or (b >= 48 and b <= 57)) then
            return false
        end
    end
    return letters >= 1
end

local function has_meaningful_comment(cmt)
    if type(cmt) ~= "string" or cmt == "" or cmt == "~" then
        return false
    end
    local trimmed = cmt:match("^%s*(.-)%s*$")
    return trimmed ~= nil and trimmed ~= "" and trimmed ~= "~"
end

local function is_sensitive_context(ctx)
    if not ctx then return false end
    if ctx.get_option then
        local ok, v = pcall(ctx.get_option, ctx, "password")
        if ok and v == true then return true end
    end
    if ctx.get_property then
        local ok, v = pcall(ctx.get_property, ctx, "password")
        if ok and (v == "1" or v == "true") then return true end
    end
    return false
end

local function split_tabs(raw)
    local out = {}
    local n = 0
    local pos = 1
    local len = #raw
    while true do
        local t = raw:find("\t", pos, true)
        n = n + 1
        if t then
            out[n] = raw:sub(pos, t - 1)
            pos = t + 1
        else
            out[n] = raw:sub(pos, len)
            break
        end
    end
    return out
end

local function parse_diag_lookup(raw)
    if type(raw) ~= "string" or raw == "" then return nil end
    local f = split_tabs(raw)
    if #f < 10 then return nil end
    local seq = tonumber(f[1])
    if not seq or seq <= 0 then return nil end
    return {
        seq = seq,
        mode = f[2] or "miss",
        src = f[3] or "",
        matched = f[4] or "",
        fb = f[5] or "none",
        cnt = tonumber(f[6]) or 0,
        tot = tonumber(f[7]) or 0,
        ph = tonumber(f[8]) or 0,
        mn = tonumber(f[9]) or 0,
        py = f[10] or "",
    }
end

local function parse_diag_lookup_exit(raw)
    if type(raw) ~= "string" or raw == "" then return nil end
    local f = split_tabs(raw)
    if #f < 3 then return nil end
    local seq = tonumber(f[1])
    if not seq or seq <= 0 then return nil end
    return {
        seq = seq,
        reason = f[2] or "dismissed",
        exit_key = f[3] or "",
        sel = f[4] or "",
        rank = tonumber(f[5]) or -1,
    }
end

local function parse_ctx_rerank(raw, py, commit_text)
    if type(raw) ~= "string" or raw == "" then return nil end
    local rr_py, action, from_s, to_s, eff_s, exact_s, morph_s, trans_s, rr_text =
        raw:match("^([^\t]*)\t([^\t]+)\t(%-?%d+)\t(%-?%d+)\t([^\t]+)\t([^\t]+)\t([^\t]+)\t([^\t]+)\t(.*)$")
    if not action then return nil end
    if py and py ~= "" and rr_py ~= "" and rr_py ~= py then
        return nil
    end
    local obj = {
        action = action,
        from = tonumber(from_s) or 0,
        to = tonumber(to_s) or 0,
        text = rr_text or "",
        eff = tonumber(eff_s) or 0.0,
        exact = tonumber(exact_s) or 0.0,
        morph = tonumber(morph_s) or 0.0,
        trans = tonumber(trans_s) or 0.0,
        hit = (rr_text ~= "" and commit_text == rr_text),
    }
    return obj
end

local function extract_selection_info(ctx, page_size)
    local rank = -1
    local cand_type = ""
    local segments = 1
    if not ctx or not ctx.composition then
        return rank, 0, segments, cand_type
    end
    local comp = ctx.composition
    if comp.toSegmentation then
        local ok, segm = pcall(comp.toSegmentation, comp)
        if ok and segm and type(segm.size) == "number" and segm.size > 0 then
            segments = segm.size
            local max_rank = -1
            for i = 0, segm.size - 1 do
                local ok_s, seg = pcall(segm.get_at, segm, i)
                if ok_s and seg then
                    local ok_c, cand = pcall(seg.get_selected_candidate, seg)
                    if ok_c and cand then
                        local si = tonumber(seg.selected_index)
                        if si and si >= 0 then
                            if si > max_rank then max_rank = si end
                        elseif max_rank < 0 then
                            max_rank = 0
                        end
                        if i == segm.size - 1 or cand_type == "" then
                            cand_type = candidate_type(cand)
                        end
                    end
                end
            end
            rank = max_rank
        end
    elseif comp.back then
        local ok_s, seg = pcall(comp.back, comp)
        if ok_s and seg then
            local ok_c, cand = pcall(seg.get_selected_candidate, seg)
            if ok_c and cand then
                local si = tonumber(seg.selected_index)
                rank = (si and si >= 0) and si or 0
                cand_type = candidate_type(cand)
            end
        end
    end
    local pg = 0
    if rank >= 0 and page_size and page_size > 0 then
        pg = floor(rank / page_size)
    end
    return rank, pg, segments, cand_type
end

------------------------------------------------------------
-- Core State Machine (Pure Lua, Independently Unit-Testable)
------------------------------------------------------------
local Core = {}

function Core.reset_global()
    global_commit_id = 0
    config_logged_key = nil
    session_serial = 0
end

function Core.new_state(cfg, opts)
    opts = opts or {}
    local resolved = {}
    for k, v in pairs(DEFAULTS) do
        resolved[k] = v
    end
    resolved.page_size = 7
    if cfg then
        for k, v in pairs(cfg) do
            resolved[k] = v
        end
    end
    local user_dir = opts.user_data_dir
    if user_dir == nil then
        user_dir = get_user_data_dir()
    end
    local log_path = opts.log_path
    if not log_path and user_dir and user_dir ~= "" then
        log_path = user_dir .. "/" .. (resolved.file_name or DEFAULTS.file_name)
    end
    return {
        cfg = resolved,
        schema_id = opts.schema_id or "wanxiang",
        user_data_dir = user_dir,
        log_path = log_path,
        clock_ms = opts.clock_ms or default_clock_ms,
        writer = opts.writer or write_line_safe,
        comp = nil,
        comp_committed = false,
        last_commit = nil,
        post_bs = nil,
        pending_retype_cid = nil,
        pending_retype_ts = nil,
        last_key_code = nil,
        last_key_repr = nil,
        active_lookup = nil,
        last_lookup_seq = 0,
        last_lookup_exit_seq = 0,
    }
end

local function emit(s, ev)
    if not s or not s.cfg.enabled then return false end
    local ok, line = pcall(encode_event, ev)
    if not ok or type(line) ~= "string" then return false end
    return s.writer(s.log_path, s.cfg.max_bytes, line)
end

function Core.emit_config_once(s)
    if not s or not s.cfg.enabled then return false end
    local key = (s.log_path or "") .. "|" .. (s.schema_id or "")
    if config_logged_key == key then
        return false
    end
    config_logged_key = key
    local rime_ver, user_id, dist = get_rime_metadata(s.user_data_dir)
    local ev = {
        ev = "config",
        ts = s.clock_ms(),
        engine = "rime",
        schema = s.schema_id,
        rime_version = rime_ver,
        user_id = user_id,
        page_size = s.cfg.page_size,
        top_k = s.cfg.top_k,
        post_bs_window_ms = s.cfg.post_bs_window_ms,
        max_bytes = s.cfg.max_bytes,
    }
    if dist and dist ~= "" then
        ev.dist = dist
    end
    return emit(s, ev)
end

function Core.flush_post_bs(s, closed_by, mark_retype, now)
    if not s or not s.post_bs then return false end
    local pb = s.post_bs
    s.post_bs = nil
    s.last_commit = nil
    local ts_now = now or s.clock_ms()
    if mark_retype then
        s.pending_retype_cid = pb.cid
        s.pending_retype_ts = ts_now
    else
        s.pending_retype_cid = nil
        s.pending_retype_ts = nil
    end
    local dur = pb.last_ts - pb.first_ts
    if dur < 0 then dur = 0 end
    local ev = {
        ev = "post_bs",
        ts = pb.last_ts,
        engine = "rime",
        schema = s.schema_id,
        cid = pb.cid,
        prev_py = pb.prev_py,
        prev_text = pb.prev_text,
        prev_len = pb.prev_len,
        bs_count = pb.bs_count,
        del_count = pb.del_count,
        ctrl_bs_count = pb.ctrl_bs_count,
        first_dt_ms = pb.first_dt_ms,
        dur_ms = dur,
        closed_by = closed_by or "key",
    }
    return emit(s, ev)
end

local function ensure_comp(s, now)
    if not s.comp then
        local retype_of = nil
        if s.pending_retype_cid and s.pending_retype_ts
            and (now - s.pending_retype_ts) <= s.cfg.post_bs_window_ms
        then
            retype_of = s.pending_retype_cid
        end
        s.pending_retype_cid = nil
        s.pending_retype_ts = nil
        s.comp = {
            start_ts = now,
            keys = as_json_array({}),
            keys_truncated = false,
            preedit_bs = 0,
            page_turns = 0,
            max_py = "",
            last_py = "",
            top_k = nil,
            top_k_py = "",
            max_py_top_k = nil,
            ctx_rerank_raw = nil,
            retype_of = retype_of,
            abort_hint = nil,
        }
    end
    return s.comp
end

local function append_comp_key(comp, k_str, now)
    local n = #comp.keys
    if n < MAX_KEYS then
        local dt = now - comp.start_ts
        if dt < 0 then dt = 0 end
        comp.keys[n + 1] = { k = k_str, dt = dt }
    else
        comp.keys_truncated = true
    end
end

function Core.on_key(s, key, ctx)
    if not s or not s.cfg.enabled then return end
    if key.release and key:release() then return end

    local code = key.keycode or 0
    -- Ignore standalone modifier presses
    if code >= KEY_MOD_MIN and code <= KEY_MOD_MAX then
        return
    end

    local now = s.clock_ms()
    local ctrl, alt, super, _ = key_has_mod(key)
    local k_str = key_repr(key, ctrl, alt, super)
    s.last_key_code = code
    s.last_key_repr = k_str

    local is_bs = (code == KEY_BACKSPACE)
    local is_del = (code == KEY_DELETE or code == KEY_KP_DELETE)
    local is_esc = (code == KEY_ESCAPE)
    local ascii_mode = (ctx and ctx.get_option and ctx:get_option("ascii_mode")) == true
    local composing = (ctx and ctx.is_composing and ctx:is_composing()) == true
    local cur_input = (ctx and ctx.input) or ""
    local in_preedit = composing or cur_input ~= ""

    -- Expire stale post_bs before processing new key
    if s.post_bs and (now - s.post_bs.last_ts) > s.cfg.post_bs_window_ms then
        Core.flush_post_bs(s, "timeout", false, now)
    end

    -- Case 1: Empty preedit BackSpace / Delete -> post_bs tracking
    -- Allowed even when ascii_mode is true if within post_bs_window_ms of a Chinese commit!
    if not in_preedit and (is_bs or is_del) and not alt and not super then
        if s.post_bs then
            s.post_bs.bs_count = s.post_bs.bs_count + 1
            if is_del then
                s.post_bs.del_count = s.post_bs.del_count + 1
            end
            if is_bs and ctrl then
                s.post_bs.ctrl_bs_count = s.post_bs.ctrl_bs_count + 1
            end
            s.post_bs.last_ts = now
            return
        elseif s.last_commit then
            local dt = now - s.last_commit.ts
            if dt >= 0 and dt <= s.cfg.post_bs_window_ms then
                s.post_bs = {
                    cid = s.last_commit.id,
                    prev_py = s.last_commit.py,
                    prev_text = s.last_commit.text,
                    prev_len = s.last_commit.len,
                    bs_count = 1,
                    del_count = is_del and 1 or 0,
                    ctrl_bs_count = (is_bs and ctrl) and 1 or 0,
                    first_ts = now,
                    last_ts = now,
                    first_dt_ms = dt,
                }
                return
            else
                s.last_commit = nil
            end
        end
        return
    end

    -- Privacy redline: in ascii_mode without active preedit, do NOT record English keystrokes
    if ascii_mode and not in_preedit then
        if s.post_bs then
            Core.flush_post_bs(s, "key", false, now)
        end
        return
    end

    -- Non-BS/Del key arrives while post_bs is open -> flush post_bs
    if s.post_bs then
        local starts_retype = (not ascii_mode) and is_printable_starter(code, ctrl, alt, super)
        Core.flush_post_bs(s, starts_retype and "retype" or "key", starts_retype, now)
    end

    -- Case 2: Currently composing (preedit active)
    if in_preedit then
        local comp = ensure_comp(s, now)
        if cur_input ~= "" then
            comp.last_py = cur_input
            if #cur_input >= #comp.max_py then
                comp.max_py = cur_input
            end
        end
        append_comp_key(comp, k_str, now)
        if is_bs then
            comp.preedit_bs = comp.preedit_bs + 1
            comp.abort_hint = "bs_clear"
        elseif is_esc then
            comp.abort_hint = "esc"
        else
            local is_page = (code == KEY_PAGE_UP or code == KEY_PAGE_DOWN)
                or (not ctrl and not alt and not super and (code == KEY_MINUS or code == KEY_EQUAL))
            if is_page then
                comp.page_turns = comp.page_turns + 1
            end
            comp.abort_hint = nil
        end
        return
    end

    -- Case 3: Not composing yet, Chinese mode -> printable starter begins new composition
    if is_printable_starter(code, ctrl, alt, super) then
        s.comp_committed = false
        local comp = ensure_comp(s, now)
        append_comp_key(comp, k_str, now)
    end
end

local function flush_active_lookup(s, outcome, sel_text, sel_rank, exit_key)
    if not s or not s.active_lookup then return false end
    local lk = s.active_lookup
    s.active_lookup = nil
    local ev = {
        ev = "lookup",
        ts = s.clock_ms(),
        engine = "rime",
        schema = s.schema_id,
        app = lk.app or "",
        py = lk.py or "",
        mode = lk.mode or "miss",
        src = lk.src or "",
        matched = lk.matched or "",
        fb = lk.fb or "none",
        cnt = lk.cnt or 0,
        tot = lk.tot or 0,
        ph = lk.ph or 0,
        mn = lk.mn or 0,
        out = outcome or "dismissed",
        sel = sel_text or "",
        rank = (sel_rank ~= nil) and sel_rank or -1,
        exit_key = exit_key or "",
    }
    return emit(s, ev)
end

function Core.sync_lookup_state(s, ctx)
    if not s or not s.cfg.enabled or not ctx or not ctx.get_property then return end
    if is_sensitive_context(ctx) then
        s.active_lookup = nil
        return
    end

    local ok_lk, raw_lk = pcall(ctx.get_property, ctx, DIAG_LOOKUP_PROPERTY)
    if ok_lk and type(raw_lk) == "string" and raw_lk ~= "" then
        local parsed = parse_diag_lookup(raw_lk)
        if parsed and parsed.seq > (s.last_lookup_seq or 0) then
            if s.active_lookup then
                flush_active_lookup(s, "replaced", "", -1, "reopen")
            end
            s.last_lookup_seq = parsed.seq
            local app_name = ""
            local ok_app, av = pcall(ctx.get_property, ctx, "app")
            if ok_app and type(av) == "string" then
                app_name = av
            end
            parsed.app = app_name
            s.active_lookup = parsed
        end
    end

    local ok_ex, raw_ex = pcall(ctx.get_property, ctx, DIAG_LOOKUP_EXIT_PROPERTY)
    if ok_ex and type(raw_ex) == "string" and raw_ex ~= "" then
        local ex = parse_diag_lookup_exit(raw_ex)
        if ex and ex.seq > (s.last_lookup_exit_seq or 0) then
            s.last_lookup_exit_seq = ex.seq
            if s.active_lookup and s.active_lookup.seq == ex.seq then
                flush_active_lookup(s, ex.reason, ex.sel, ex.rank, ex.exit_key)
            end
        end
    end
end

function Core.on_filter_top_k(s, py, sampled, ctx)
    if not s or not s.cfg.enabled then return end
    if is_sensitive_context(ctx) then return end
    Core.sync_lookup_state(s, ctx)
    if not py or py == "" then return end
    local now = s.clock_ms()
    local comp = ensure_comp(s, now)
    comp.top_k = sampled
    comp.top_k_py = py
    comp.last_py = py
    if #py >= #comp.max_py then
        comp.max_py = py
        comp.max_py_top_k = sampled
    end
    if ctx and ctx.get_property then
        local ok, rr = pcall(ctx.get_property, ctx, RERANK_META_PROPERTY)
        if ok and type(rr) == "string" and rr ~= "" then
            comp.ctx_rerank_raw = rr
        else
            comp.ctx_rerank_raw = nil
        end
    end
end

function Core.on_update(s, ctx)
    if not s or not s.cfg.enabled or not ctx then return end
    if is_sensitive_context(ctx) then
        s.active_lookup = nil
        s.comp = nil
        return
    end
    Core.sync_lookup_state(s, ctx)

    local composing = (ctx.is_composing and ctx:is_composing()) == true
    local cur_input = ctx.input or ""

    if composing or cur_input ~= "" then
        s.comp_committed = false
        local comp = ensure_comp(s, s.clock_ms())
        if cur_input ~= "" then
            comp.last_py = cur_input
            if #cur_input >= #comp.max_py then
                comp.max_py = cur_input
            end
        end
        return
    end

    -- Composition became empty!
    if s.comp_committed then
        s.comp_committed = false
        s.comp = nil
        return
    end

    if s.active_lookup then
        flush_active_lookup(s, "abort", "", -1, s.last_key_repr or "clear")
    end

    if s.comp then
        local comp = s.comp
        s.comp = nil
        if comp.max_py ~= "" then
            local ev = {
                ev = "abort",
                ts = s.clock_ms(),
                engine = "rime",
                schema = s.schema_id,
                py = comp.max_py,
                preedit_bs = comp.preedit_bs,
                page_turns = comp.page_turns,
                reason = comp.abort_hint or "clear",
                top_k = comp.max_py_top_k or comp.top_k or as_json_array({}),
                keys = comp.keys,
            }
            if comp.keys_truncated then
                ev.keys_truncated = true
            end
            emit(s, ev)
        end
    end
end

function Core.on_commit(s, ctx)
    if not s or not s.cfg.enabled or not ctx then return end
    if is_sensitive_context(ctx) then
        s.active_lookup = nil
        s.comp = nil
        s.comp_committed = true
        return
    end
    Core.sync_lookup_state(s, ctx)

    local ok_t, text = pcall(ctx.get_commit_text, ctx)
    if not ok_t or type(text) ~= "string" or text == "" then
        if s.active_lookup then
            flush_active_lookup(s, "abort", "", -1, "empty_commit")
        end
        s.comp = nil
        s.comp_committed = true
        return
    end

    local now = s.clock_ms()
    local ascii_mode = (ctx.get_option and ctx:get_option("ascii_mode")) == true
    local py = ctx.input or ""
    if py == "" and s.comp then
        py = s.comp.last_py or ""
    end

    -- Skip raw ASCII-mode commits that did not originate from an active Rime composition
    if ascii_mode and py == "" and not s.comp and not s.active_lookup then
        return
    end

    -- If a post_bs burst was still open (e.g. programmatic commit), flush it as retype
    if s.post_bs then
        Core.flush_post_bs(s, "retype", true, now)
    end

    local comp = s.comp
    s.comp = nil
    s.comp_committed = true

    local page_size = s.cfg.page_size or 7
    local rank, pg, segments, ctype = extract_selection_info(ctx, page_size)
    local trigger = infer_trigger(s.last_key_code, s.last_key_repr, py, text)
    if trigger == "enter_raw" then
        rank = -1
        pg = 0
        ctype = "raw"
    elseif ctype == "" then
        if trigger == "punct" and rank < 0 then
            ctype = "punct"
        else
            ctype = (rank >= 0) and "phrase" or "raw"
        end
    end

    -- Emit lookup event BEFORE normal commit if this commit selected from an active ';' overlay.
    if s.active_lookup then
        flush_active_lookup(s, "selected", text, rank, "")
    end

    local top_k = nil
    if comp and comp.top_k then
        top_k = comp.top_k
    else
        top_k = as_json_array({})
    end

    local rr_raw = nil
    if ctx.get_property then
        local ok_rr, v = pcall(ctx.get_property, ctx, RERANK_META_PROPERTY)
        if ok_rr and type(v) == "string" and v ~= "" then
            rr_raw = v
        end
    end
    if (not rr_raw or rr_raw == "") and comp then
        rr_raw = comp.ctx_rerank_raw
    end
    local ctx_rerank = parse_ctx_rerank(rr_raw, py, text)

    local retype_of = comp and comp.retype_of or nil
    if not retype_of and s.pending_retype_cid and s.pending_retype_ts
        and (now - s.pending_retype_ts) <= s.cfg.post_bs_window_ms
    then
        retype_of = s.pending_retype_cid
        s.pending_retype_cid = nil
        s.pending_retype_ts = nil
    end

    global_commit_id = global_commit_id + 1
    local cid = global_commit_id
    local text_len = utf8_char_count(text)

    local ev = {
        ev = "commit",
        ts = now,
        id = cid,
        engine = "rime",
        schema = s.schema_id,
        py = py,
        text = text,
        len = text_len,
        rank = rank,
        pg = pg,
        page_size = page_size,
        segments = segments,
        type = ctype,
        trigger = trigger,
        top_k = top_k,
        preedit_bs = comp and comp.preedit_bs or 0,
        page_turns = comp and comp.page_turns or 0,
        keys = comp and comp.keys or as_json_array({}),
    }
    if comp and comp.keys_truncated then
        ev.keys_truncated = true
    end
    if ctx_rerank then
        ev.ctx_rerank = ctx_rerank
    end
    if retype_of then
        ev.retype_of = retype_of
    end

    emit(s, ev)

    if text_len > 0 then
        s.last_commit = {
            id = cid,
            ts = now,
            py = py,
            text = text,
            len = text_len,
        }
    end
end

function Core.on_fini(s)
    if not s or not s.cfg.enabled then return end
    if s.active_lookup then
        flush_active_lookup(s, "abort", "", -1, "fini")
    end
    if s.post_bs then
        Core.flush_post_bs(s, "fini", false, s.clock_ms())
    end
end

------------------------------------------------------------
-- Rime Session Attachment
------------------------------------------------------------
local function attach_or_create_state(env)
    local engine = env and env.engine
    local ctx = engine and engine.context
    local schema = engine and engine.schema
    local config = schema and schema.config
    local schema_id = (schema and schema.schema_id) or "wanxiang"

    local id = ctx and ctx.get_property and ctx:get_property(SESSION_PROPERTY) or nil
    local s = (id and id ~= "") and sessions[id] or nil
    if not s then
        if not id or id == "" then
            session_serial = session_serial + 1
            id = tostring(session_serial)
            if ctx and ctx.set_property then
                ctx:set_property(SESSION_PROPERTY, id)
            end
        end
        s = Core.new_state(load_config(config, schema), {
            schema_id = schema_id,
        })
        s.id = id
        sessions[id] = s
    else
        s.cfg = load_config(config, schema)
        s.schema_id = schema_id
    end
    env.state = s
    return s
end

------------------------------------------------------------
-- Rime Processor (P): pure passive observer, ALWAYS returns kNoop (2)
------------------------------------------------------------
local P = {}

function P.init(env)
    pcall(function()
        local s = attach_or_create_state(env)
        if not s.cfg.enabled then return end
        Core.emit_config_once(s)
        local ctx = env.engine.context
        if ctx.commit_notifier then
            env._commit_conn = ctx.commit_notifier:connect(function(c)
                pcall(Core.on_commit, s, c)
            end)
        end
        if ctx.update_notifier then
            env._update_conn = ctx.update_notifier:connect(function(c)
                pcall(Core.on_update, s, c)
            end)
        end
    end)
end

function P.func(key, env)
    local s = env and env.state
    if s and s.cfg.enabled then
        pcall(Core.on_key, s, key, env.engine.context)
    end
    return K_NOOP
end

function P.fini(env)
    pcall(function()
        if env._commit_conn then
            env._commit_conn:disconnect()
            env._commit_conn = nil
        end
        if env._update_conn then
            env._update_conn:disconnect()
            env._update_conn = nil
        end
        local s = env.state
        if s then
            Core.on_fini(s)
            if sessions[s.id] == s then
                sessions[s.id] = nil
            end
        end
        env.state = nil
    end)
end

------------------------------------------------------------
-- Rime Filter (F): shallow top_k observer, yields all candidates unchanged
------------------------------------------------------------
local F = {}

function F.init(env)
    pcall(attach_or_create_state, env)
end

function F.func(input, env)
    local s = env and env.state
    if not s or not s.cfg.enabled then
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    local ctx = env.engine and env.engine.context
    local py = (ctx and ctx.input) or ""
    local limit = s.cfg.top_k or 5
    local sampled = nil
    local count = 0

    for cand in input:iter() do
        if count < limit and py ~= "" then
            count = count + 1
            if not sampled then
                sampled = as_json_array({})
                -- Register immediately on 1st candidate so lazy coroutine suspension
                -- after page_size still preserves all yielded candidates up to top_k.
                pcall(Core.on_filter_top_k, s, py, sampled, ctx)
            end
            local text = cand.text or ""
            local item = {
                t = text,
                ty = candidate_type(cand),
            }
            if is_ascii_english_text(text) then
                item.c = has_meaningful_comment(cand.comment) and 1 or 0
            end
            sampled[count] = item
        end
        yield(cand)
    end

    -- Clear stale top_k explicitly when input yields 0 candidates (prevents ghost candidates like onbo->onboard persisting on onboot).
    if count == 0 and py ~= "" then
        pcall(Core.on_filter_top_k, s, py, as_json_array({}), ctx)
    end
end

function F.fini(env)
    env.state = nil
end

return {
    P = P,
    F = F,
    _core = Core,
    _defaults = DEFAULTS,
    _encode_json = encode_value,
    _encode_event = encode_event,
    _as_json_array = as_json_array,
    _utf8_char_count = utf8_char_count,
}
