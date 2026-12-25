-- semicolon_translator.lua
-- Pure local, zero-hardcoding semicolon (;) on-demand Chinese->English translation,
-- English phonetic / morphological / abbreviation expansion, and non-intrusive
-- concise Chinese comments on regular English candidates.
--
-- Compatible with Lua 5.3/5.4/5.5 (Linux fcitx5-rime) and LuaJIT 2.1 (Android Trime).
--
-- Mounting in wanxiang.custom.yaml:
--   engine/processors/@before 2: lua_processor@*semicolon_translator*P
--   engine/filters/@before last: lua_filter@*semicolon_translator*F

local byte = string.byte
local char = string.char
local sub = string.sub
local find = string.find
local gsub = string.gsub
local lower = string.lower
local concat = table.concat
local sort = table.sort
local floor = math.floor
local abs = math.abs
local min = math.min
local type = type
local tostring = tostring
local tonumber = tonumber
local pairs = pairs
local pcall = pcall

local K_ACCEPTED = 1
local K_NOOP = 2

local KEY_SEMICOLON = 0x3b
local KEY_SPACE = 0x20
local KEY_MINUS = 0x2d
local KEY_EQUAL = 0x3d
local KEY_BACKSPACE = 0xff08
local KEY_TAB = 0xff09
local KEY_ISO_LEFT_TAB = 0xfe20
local KEY_ESCAPE = 0xff1b
local KEY_HOME = 0xff50
local KEY_UP = 0xff52
local KEY_DOWN = 0xff54
local KEY_PAGE_UP = 0xff55
local KEY_PAGE_DOWN = 0xff56
local KEY_END = 0xff57
local KEY_KP_0 = 0xffb0
local KEY_KP_9 = 0xffb9
local KEY_MOD_MIN = 0xffe1
local KEY_MOD_MAX = 0xffee

local SESSION_PROPERTY = "semicolon_translator.session_id"
local DIAG_LOOKUP_PROPERTY = "diag_lookup"
local DIAG_LOOKUP_EXIT_PROPERTY = "diag_lookup_exit"
local sessions = setmetatable({}, { __mode = "v" })
local session_serial = 0
local lookup_serial = 0

-- Module-level shared dictionary caches (loaded lazily, at most once per process per path).
-- Disk-backed sorted TSV indices keep open file handles + tiny 512-entry 2-gen LRU caches (<0.2 MB RAM).
local dict_cache = {
    zh_en = {},
    en_trans = {},
    en_ec = {},
    en_expand = {},
    en_fuzzy = {},
}

local DICT_FILES = {
    zh_en = { "zh_en_full.tsv", "chinese-english.dict" },
    en_trans = { "en_full.tsv", "english-translation.dict" },
    en_ec = { "english_chinese.txt" },
    en_expand = { "en_expand_full.tsv", "english-expansion.dict" },
    en_fuzzy = { "en_fuzzy_vocab.txt" },
}

-- Productive English prefixes & short prepositions allowed for generic decompounding.
-- Also supplies concise gloss hints for bound affixes that lack standalone meanings.
local COMMON_PREFIXES = {
    on = "在/开启",
    ["in"] = "内/入",
    un = "非/取消",
    re = "再/重",
    de = "去/反",
    pre = "预/前",
    sub = "子/次",
    out = "外/出",
    off = "离/关",
    over = "过/覆",
    auto = "自动",
    anti = "反/抗",
    post = "后",
    non = "非",
    self = "自",
    multi = "多",
    micro = "微",
    macro = "宏",
    co = "共/协",
    up = "上",
    down = "下",
    by = "旁/按",
    to = "至",
    at = "在",
    no = "无/非",
}

-- Header line boundary in Wanxiang's lua/data/english_chinese.txt where periodic-table
-- element entries precede the main alphabetical dictionary.
local EC_HEADER_ELEMENT_MAX_LINE = 85

local SPECIAL_TAGS = {
    "wanxiang_reverse",
    "unicode",
    "number",
    "calculator",
    "shijian",
    "super_symbol",
    "super_sym",
    "super_emoji",
    "super_sym_pre",
    "super_emoji_pre",
    "punct",
    "email",
    "url",
}

-- Productive Chinese particles stripped in order (1:1 with chineseenglish.cpp).
local SUFFIX_RULES = {
    { "的", 1 },
    { "地", 1 },
    { "得", 1 },
    { "们", 1 },
    { "了", 1 },
    { "过", 1 },
    { "着", 1 },
    { "中", 2 },
}

local DEFAULTS = {
    enabled = true,
    dict_dir = "",
    zh_en_enabled = true,
    zh_en_max_candidates = 14,
    zh_en_comment_max_meanings = 1,
    zh_en_comment_max_cols = 24,
    en_expand_enabled = true,
    en_expand_max_candidates = 14,
    en_phonetic_enabled = true,
    en_comment_enabled = true,
    en_comment_max_meanings = 1,
    en_comment_max_cols = 20,
    en_comment_max_candidates = 2,
    en_comment_total_max_cols = 32,
    en_comment_min_len = 2,
    en_zero_cand_fallback = true,
    en_zero_cand_fallback_min_len = 4,
    en_zero_cand_fallback_max = 3,
}

------------------------------------------------------------
-- Pure Lua String & UTF-8 Helpers (LuaJIT 2.1 + Lua 5.5 safe)
------------------------------------------------------------
local function trim(s)
    if type(s) ~= "string" or s == "" then return "" end
    local len = #s
    local i = 1
    while i <= len do
        local b = byte(s, i)
        if b ~= 32 and b ~= 9 and b ~= 13 and b ~= 10 then break end
        i = i + 1
    end
    local j = len
    while j >= i do
        local b = byte(s, j)
        if b ~= 32 and b ~= 9 and b ~= 13 and b ~= 10 then break end
        j = j - 1
    end
    if i > j then return "" end
    if i == 1 and j == len then return s end
    return sub(s, i, j)
end

-- ASCII-only lowercase + collapse whitespace runs (1:1 with englishexpansion.cpp).
local function normalize_en_phrase(s)
    if type(s) ~= "string" or s == "" then return "" end
    local t = trim(s)
    if t == "" then return "" end
    if find(t, "%s%s") or find(t, "[\t\r\n]") then
        t = gsub(t, "%s+", " ")
    end
    return lower(t)
end

-- ASCII-only lowercase + trim (1:1 with englishtranslation.cpp).
local function normalize_en_word(s)
    if type(s) ~= "string" or s == "" then return "" end
    return lower(trim(s))
end

-- Fast check: pure ASCII English word/phrase (contains >= 1 ASCII letter,
-- only [A-Za-z0-9' ._-] bytes). Rejects any UTF-8 Chinese byte on byte #1.
local function is_ascii_english(s, min_letters)
    if type(s) ~= "string" or s == "" then return false end
    local len = #s
    local letters = 0
    local req = min_letters or 1
    for i = 1, len do
        local b = byte(s, i)
        if b >= 0x80 then
            return false
        elseif (b >= 65 and b <= 90) or (b >= 97 and b <= 122) then
            letters = letters + 1
        elseif not (b == 32 or b == 39 or b == 45 or b == 46 or b == 95 or (b >= 48 and b <= 57)) then
            return false
        end
    end
    return letters >= req
end

local function is_pure_ascii_alpha(s)
    if type(s) ~= "string" or s == "" then return false end
    for i = 1, #s do
        local b = byte(s, i)
        if not ((b >= 65 and b <= 90) or (b >= 97 and b <= 122)) then
            return false
        end
    end
    return true
end

-- Bounded Optimal String Alignment (Damerau-Levenshtein with adjacent transposition = 1).
-- Returns edit distance <= max_d, or max_d + 1 if distance exceeds max_d.
-- Reuses small module-level scratch rows for zero per-call table allocation.
local osa_row_p2 = {}
local osa_row_p1 = {}
local osa_row_cur = {}

local function osa_bounded(a, b, max_d)
    local la = #a
    local lb = #b
    if abs(la - lb) > max_d then
        return max_d + 1
    end
    if a == b then return 0 end
    if la == 0 then return lb end
    if lb == 0 then return la end

    local inf = max_d + 1
    local p2 = osa_row_p2
    local p1 = osa_row_p1
    local cur = osa_row_cur

    for j = 0, lb do
        p1[j] = j
    end

    for i = 1, la do
        local ai = byte(a, i)
        local ai_prev = (i > 1) and byte(a, i - 1) or -1
        cur[0] = i
        local j_lo = i - max_d
        if j_lo < 1 then j_lo = 1 end
        local j_hi = i + max_d
        if j_hi > lb then j_hi = lb end
        if j_lo > 1 then
            cur[j_lo - 1] = inf
        end
        local row_min = inf
        for j = j_lo, j_hi do
            local bj = byte(b, j)
            local cost = (ai == bj) and 0 or 1
            local v = p1[j] + 1
            local ins = cur[j - 1] + 1
            if ins < v then v = ins end
            local sub_v = p1[j - 1] + cost
            if sub_v < v then v = sub_v end
            if i > 1 and j > 1 and ai == byte(b, j - 1) and ai_prev == bj then
                local tr = p2[j - 2] + 1
                if tr < v then v = tr end
            end
            cur[j] = v
            if v < row_min then row_min = v end
        end
        if j_hi < lb then
            cur[j_hi + 1] = inf
        end
        if row_min > max_d then
            return inf
        end
        p2, p1, cur = p1, cur, p2
    end
    osa_row_p2, osa_row_p1, osa_row_cur = p2, p1, cur
    return p1[lb]
end

local function common_prefix_len(a, b)
    local lim = min(#a, #b)
    local n = 0
    for i = 1, lim do
        if byte(a, i) ~= byte(b, i) then break end
        n = n + 1
    end
    return n
end

local function is_han_codepoint(cp)
    return (cp >= 0x4E00 and cp <= 0x9FFF)
        or (cp >= 0x3400 and cp <= 0x4DBF)
        or (cp >= 0x20000 and cp <= 0x2A6DF)
        or (cp >= 0x2A700 and cp <= 0x2EE5F)
        or (cp >= 0x30000 and cp <= 0x323AF)
        or (cp >= 0xF900 and cp <= 0xFAFF)
        or (cp >= 0x2F800 and cp <= 0x2FA1F)
end

local function contains_han(s)
    if type(s) ~= "string" or s == "" then return false end
    local i = 1
    local n = #s
    while i <= n do
        local b1 = byte(s, i)
        if b1 < 0x80 then
            i = i + 1
        elseif b1 < 0xE0 then
            i = i + 2
        elseif b1 <= 0xEF then
            if i + 2 > n then return false end
            local b2, b3 = byte(s, i + 1), byte(s, i + 2)
            local cp = (b1 - 0xE0) * 4096 + (b2 - 0x80) * 64 + (b3 - 0x80)
            if is_han_codepoint(cp) then return true end
            i = i + 3
        elseif b1 <= 0xF4 then
            if i + 3 > n then return false end
            local b2, b3, b4 = byte(s, i + 1), byte(s, i + 2), byte(s, i + 3)
            local cp = (b1 - 0xF0) * 262144 + (b2 - 0x80) * 4096 + (b3 - 0x80) * 64 + (b4 - 0x80)
            if is_han_codepoint(cp) then return true end
            i = i + 4
        else
            return false
        end
    end
    return false
end

-- Decodes valid UTF-8 byte offsets: offsets[1] = 1, ..., offsets[chars+1] = #s + 1.
-- Returns nil if invalid UTF-8.
local function utf8_offsets(s)
    if type(s) ~= "string" then return nil, 0 end
    local n = #s
    local offsets = { 1 }
    local count = 0
    local i = 1
    while i <= n do
        local b1 = byte(s, i)
        local step
        if b1 < 0x80 then
            step = 1
        elseif b1 >= 0xC0 and b1 < 0xE0 then
            step = 2
        elseif b1 >= 0xE0 and b1 < 0xF0 then
            step = 3
        elseif b1 >= 0xF0 and b1 < 0xF8 then
            step = 4
        else
            return nil, 0
        end
        if i + step - 1 > n then
            return nil, 0
        end
        for k = 1, step - 1 do
            local bk = byte(s, i + k)
            if bk < 0x80 or bk > 0xBF then
                return nil, 0
            end
        end
        i = i + step
        count = count + 1
        offsets[count + 1] = i
    end
    return offsets, count
end

local function is_wide_codepoint(cp)
    return (cp >= 0x1100 and cp <= 0x115F)
        or (cp >= 0x2010 and cp <= 0x2027)
        or (cp >= 0x2E80 and cp <= 0xA4CF)
        or (cp >= 0xAC00 and cp <= 0xD7A3)
        or (cp >= 0xF900 and cp <= 0xFAFF)
        or (cp >= 0xFE10 and cp <= 0xFE19)
        or (cp >= 0xFE30 and cp <= 0xFE6F)
        or (cp >= 0xFF00 and cp <= 0xFF60)
        or (cp >= 0xFFE0 and cp <= 0xFFE6)
        or (cp >= 0x20000 and cp <= 0x3FFFF)
end

-- Approximate half-width display column count (ASCII=1, CJK/fullwidth=2).
-- Conservative on wide punctuation so horizontal candidate bars never overflow.
local function utf8_display_width(s)
    if type(s) ~= "string" or s == "" then return 0 end
    local i = 1
    local n = #s
    local w = 0
    while i <= n do
        local b1 = byte(s, i)
        if b1 < 0x80 then
            w = w + 1
            i = i + 1
        elseif b1 < 0xE0 then
            if i + 1 > n then break end
            w = w + 1
            i = i + 2
        elseif b1 <= 0xEF then
            if i + 2 > n then break end
            local b2, b3 = byte(s, i + 1), byte(s, i + 2)
            local cp = (b1 - 0xE0) * 4096 + (b2 - 0x80) * 64 + (b3 - 0x80)
            w = w + (is_wide_codepoint(cp) and 2 or 1)
            i = i + 3
        elseif b1 <= 0xF4 then
            if i + 3 > n then break end
            local b2, b3, b4 = byte(s, i + 1), byte(s, i + 2), byte(s, i + 3)
            local cp = (b1 - 0xF0) * 262144 + (b2 - 0x80) * 4096 + (b3 - 0x80) * 64 + (b4 - 0x80)
            w = w + (is_wide_codepoint(cp) and 2 or 1)
            i = i + 4
        else
            w = w + 1
            i = i + 1
        end
    end
    return w
end

-- Truncate a UTF-8 string cleanly to at most max_cols display columns, appending '…'.
local function truncate_utf8_cols(s, max_cols)
    if type(s) ~= "string" or s == "" or not max_cols or max_cols <= 0 then
        return ""
    end
    if utf8_display_width(s) <= max_cols then
        return s
    end
    local ellipsis = "…"
    local ellipsis_w = 2
    if max_cols <= ellipsis_w then
        return ellipsis
    end
    local limit = max_cols - ellipsis_w
    local i = 1
    local n = #s
    local w = 0
    local cut = 0
    while i <= n do
        local b1 = byte(s, i)
        local step = 1
        local cw = 1
        if b1 < 0x80 then
            step = 1
            cw = 1
        elseif b1 < 0xE0 then
            step = 2
            cw = 1
        elseif b1 <= 0xEF then
            step = 3
            if i + 2 <= n then
                local b2, b3 = byte(s, i + 1), byte(s, i + 2)
                local cp = (b1 - 0xE0) * 4096 + (b2 - 0x80) * 64 + (b3 - 0x80)
                cw = is_wide_codepoint(cp) and 2 or 1
            end
        elseif b1 <= 0xF4 then
            step = 4
            if i + 3 <= n then
                local b2, b3, b4 = byte(s, i + 1), byte(s, i + 2), byte(s, i + 3)
                local cp = (b1 - 0xF0) * 262144 + (b2 - 0x80) * 4096 + (b3 - 0x80) * 64 + (b4 - 0x80)
                cw = is_wide_codepoint(cp) and 2 or 1
            end
        end
        if i + step - 1 > n or w + cw > limit then
            break
        end
        w = w + cw
        cut = i + step - 1
        i = i + step
    end
    if cut <= 0 then
        return ellipsis
    end
    local prefix = sub(s, 1, cut)
    prefix = gsub(prefix, "[%s/,;%.%(%[]+$", "")
    prefix = gsub(prefix, "(、|；|，|（)+$", "")
    if prefix == "" then
        return ellipsis
    end
    return prefix .. ellipsis
end

local function is_attributive_particle(ch)
    return ch == "的" or ch == "地" or ch == "得"
end

local function is_absolute_path(path)
    if type(path) ~= "string" or path == "" then return false end
    local b1 = byte(path, 1)
    if b1 == 47 or b1 == 92 then return true end
    return path:match("^[A-Za-z]:[/\\]") ~= nil
end

local function strip_trailing_sep(dir)
    if type(dir) ~= "string" or dir == "" then return nil end
    return (gsub(dir, "[/\\]+$", ""))
end

local function file_readable(path)
    if not path or path == "" then return false end
    local f = io.open(path, "r")
    if not f then return false end
    f:close()
    return true
end

------------------------------------------------------------
-- Config & Path Resolution (Zero Hardcoding)
------------------------------------------------------------
local function get_rime_dirs(opts)
    local user_dir = opts and opts.user_data_dir or nil
    local shared_dir = opts and opts.shared_data_dir or nil
    if not user_dir and rime_api and rime_api.get_user_data_dir then
        local ok, d = pcall(rime_api.get_user_data_dir)
        if ok and type(d) == "string" and d ~= "" then
            user_dir = d
        end
    end
    if not shared_dir and rime_api and rime_api.get_shared_data_dir then
        local ok, d = pcall(rime_api.get_shared_data_dir)
        if ok and type(d) == "string" and d ~= "" then
            shared_dir = d
        end
    end
    return strip_trailing_sep(user_dir), strip_trailing_sep(shared_dir)
end

local function resolve_dict_path(filenames, cfg, opts)
    local list = type(filenames) == "table" and filenames or { filenames }
    local user_dir, shared_dir = get_rime_dirs(opts)
    local custom_dir = cfg and trim(cfg.dict_dir or "") or ""

    for f_idx = 1, #list do
        local filename = list[f_idx]
        local candidates = {}
        local n = 0
        local function add(p)
            if p and p ~= "" then
                n = n + 1
                candidates[n] = p
            end
        end

        if custom_dir ~= "" then
            local clean = strip_trailing_sep(custom_dir)
            if is_absolute_path(clean) then
                add(clean .. "/" .. filename)
                if filename == "english_chinese.txt" then
                    add(clean .. "/../lua/data/" .. filename)
                    add(clean .. "/lua/data/" .. filename)
                end
            elseif user_dir then
                add(user_dir .. "/" .. clean .. "/" .. filename)
            end
        end

        if filename == "english_chinese.txt" then
            if user_dir then
                add(user_dir .. "/lua/data/" .. filename)
                add(user_dir .. "/data/" .. filename)
                add(user_dir .. "/dicts/" .. filename)
                add(user_dir .. "/" .. filename)
            end
            if shared_dir and shared_dir ~= user_dir then
                add(shared_dir .. "/lua/data/" .. filename)
                add(shared_dir .. "/dicts/" .. filename)
                add(shared_dir .. "/" .. filename)
            end
        else
            if user_dir then
                add(user_dir .. "/dicts/" .. filename)
                add(user_dir .. "/opencc/" .. filename)
                add(user_dir .. "/" .. filename)
            end
            if shared_dir and shared_dir ~= user_dir then
                add(shared_dir .. "/dicts/" .. filename)
                add(shared_dir .. "/" .. filename)
            end
        end

        for i = 1, n do
            if file_readable(candidates[i]) then
                return candidates[i]
            end
        end
    end
    return nil
end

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
    if not ok or type(v) ~= "string" then return fallback end
    return v
end

local function load_config(config)
    local cfg = {}
    for k, v in pairs(DEFAULTS) do
        cfg[k] = v
    end
    if not config then return cfg end

    cfg.enabled = read_bool(config, "semicolon_translator/enabled", DEFAULTS.enabled)
    cfg.dict_dir = read_string(config, "semicolon_translator/dict_dir", DEFAULTS.dict_dir)
    cfg.zh_en_enabled = read_bool(config, "semicolon_translator/zh_en_enabled", DEFAULTS.zh_en_enabled)
    cfg.zh_en_max_candidates = read_int(config, "semicolon_translator/zh_en_max_candidates", DEFAULTS.zh_en_max_candidates, 1, 28)
    cfg.zh_en_comment_max_meanings = read_int(config, "semicolon_translator/zh_en_comment_max_meanings", DEFAULTS.zh_en_comment_max_meanings, 0, 3)
    cfg.zh_en_comment_max_cols = read_int(config, "semicolon_translator/zh_en_comment_max_cols", DEFAULTS.zh_en_comment_max_cols, 0, 120)
    cfg.en_expand_enabled = read_bool(config, "semicolon_translator/en_expand_enabled", DEFAULTS.en_expand_enabled)
    cfg.en_expand_max_candidates = read_int(config, "semicolon_translator/en_expand_max_candidates", DEFAULTS.en_expand_max_candidates, 1, 28)
    cfg.en_phonetic_enabled = read_bool(config, "semicolon_translator/en_phonetic_enabled", DEFAULTS.en_phonetic_enabled)
    cfg.en_comment_enabled = read_bool(config, "semicolon_translator/en_comment_enabled", DEFAULTS.en_comment_enabled)
    cfg.en_comment_max_meanings = read_int(config, "semicolon_translator/en_comment_max_meanings", DEFAULTS.en_comment_max_meanings, 1, 3)
    cfg.en_comment_max_cols = read_int(config, "semicolon_translator/en_comment_max_cols", DEFAULTS.en_comment_max_cols, 0, 120)
    cfg.en_comment_max_candidates = read_int(config, "semicolon_translator/en_comment_max_candidates", DEFAULTS.en_comment_max_candidates, 0, 20)
    cfg.en_comment_total_max_cols = read_int(config, "semicolon_translator/en_comment_total_max_cols", DEFAULTS.en_comment_total_max_cols, 0, 400)
    cfg.en_comment_min_len = read_int(config, "semicolon_translator/en_comment_min_len", DEFAULTS.en_comment_min_len, 1, 10)
    cfg.en_zero_cand_fallback = read_bool(config, "semicolon_translator/en_zero_cand_fallback", DEFAULTS.en_zero_cand_fallback)
    cfg.en_zero_cand_fallback_min_len = read_int(config, "semicolon_translator/en_zero_cand_fallback_min_len", DEFAULTS.en_zero_cand_fallback_min_len, 3, 10)
    cfg.en_zero_cand_fallback_max = read_int(config, "semicolon_translator/en_zero_cand_fallback_max", DEFAULTS.en_zero_cand_fallback_max, 1, 5)
    return cfg
end

------------------------------------------------------------
-- Pure-Lua On-Disk Sorted TSV Binary Search Index (0 Big-Table RAM!)
-- Compatible with Lua 5.3/5.4/5.5 (fcitx5-rime) and LuaJIT 2.1 (Android Trime).
-- Invariant: keys are unique and strictly sorted in raw UTF-8 byte order (key\tvalue\n).
------------------------------------------------------------
local BinarySearchDict = {}

local function bsd_cache_get(bd, key)
    local v = bd.cache_cur[key]
    if v ~= nil then return v end
    v = bd.cache_prev[key]
    if v ~= nil then
        bd.cache_cur[key] = v
        bd.cache_cur_n = bd.cache_cur_n + 1
        return v
    end
    return nil
end

local function bsd_cache_put(bd, key, val)
    if bd.cache_cur_n >= bd.cache_half then
        bd.cache_prev = bd.cache_cur
        bd.cache_cur = {}
        bd.cache_cur_n = 0
    end
    bd.cache_cur[key] = val
    bd.cache_cur_n = bd.cache_cur_n + 1
end

local function strip_cr(line)
    local n = #line
    if n > 0 and byte(line, n) == 13 then
        return sub(line, 1, n - 1)
    end
    return line
end

-- Strict raw UTF-8 byte-order comparison (< 0 if a < b, 0 if a == b, > 0 if a > b).
-- Immune to LC_COLLATE / strcoll(): Lua 5.3/5.4/5.5 string '<' follows host locale
-- (e.g. en_US.UTF-8 in fcitx5), which ignores spaces/hyphens and breaks binary search
-- over byte-sorted TSV indices (~32% miss rate on en_full.tsv).
local function byte_cmp(a, b)
    if a == b then return 0 end
    local la, lb = #a, #b
    local lim = (la < lb) and la or lb
    for i = 1, lim do
        local ba = byte(a, i)
        local bb = byte(b, i)
        if ba ~= bb then
            return ba - bb
        end
    end
    return la - lb
end

function BinarySearchDict.open(path, opts)
    if not path or path == "" then return nil end
    local fh = io.open(path, "rb")
    if not fh then return nil end
    local size = fh:seek("end") or 0
    if size <= 0 then
        fh:close()
        return nil
    end
    local half = (opts and opts.lru_half) or 256
    return {
        is_bsd = true,
        path = path,
        fh = fh,
        size = size,
        cache_cur = {},
        cache_prev = {},
        cache_cur_n = 0,
        cache_half = half,
    }
end

function BinarySearchDict.close(bd)
    if bd and bd.fh then
        pcall(bd.fh.close, bd.fh)
        bd.fh = nil
    end
end

-- Exact UTF-8 byte-order binary search.
-- Returns payload string after first '\t', or nil if key is absent.
function BinarySearchDict.get(bd, key)
    if not bd or not bd.fh or type(key) ~= "string" or key == "" then
        return nil
    end
    local cached = bsd_cache_get(bd, key)
    if cached ~= nil then
        return cached or nil
    end

    local fh = bd.fh
    local lo = 0
    local hi = bd.size
    local found = nil

    while lo < hi do
        local mid = floor((lo + hi) / 2)
        local line_start = mid
        if mid > lo then
            -- Seek to mid - 1 and read through '\n' so line_start is ALWAYS
            -- the exact first line start >= mid (handles byte mid-1 == '\n' cleanly).
            fh:seek("set", mid - 1)
            local partial = fh:read("*l")
            if partial == nil then
                hi = mid
                line_start = hi
            else
                line_start = fh:seek()
            end
        else
            fh:seek("set", lo)
        end

        if line_start >= hi then
            hi = mid
        else
            local line = fh:read("*l")
            if not line then
                hi = mid
            else
                local next_pos = fh:seek()
                line = strip_cr(line)
                local tab = find(line, "\t", 1, true)
                local line_key = tab and sub(line, 1, tab - 1) or line
                local cmp = byte_cmp(line_key, key)
                if cmp == 0 then
                    found = tab and sub(line, tab + 1) or ""
                    break
                elseif cmp < 0 then
                    lo = next_pos
                else
                    hi = mid
                end
            end
        end
    end

    bsd_cache_put(bd, key, found or false)
    return found
end

-- Lower-bound prefix scan: returns array of { key = k, payload = p } for lines
-- whose key starts with prefix (up to max_scan lines / max_results matching predicate).
function BinarySearchDict.scan_prefix(bd, prefix, max_results, filter_fn)
    if not bd or not bd.fh or type(prefix) ~= "string" or prefix == "" then
        return nil
    end
    local lim = max_results or 14
    if lim <= 0 then return nil end

    local fh = bd.fh
    local lo = 0
    local hi = bd.size

    -- Find first line_start whose line_key >= prefix
    while lo < hi do
        local mid = floor((lo + hi) / 2)
        local line_start = mid
        if mid > lo then
            fh:seek("set", mid - 1)
            local partial = fh:read("*l")
            if partial == nil then
                hi = mid
                line_start = hi
            else
                line_start = fh:seek()
            end
        else
            fh:seek("set", lo)
        end

        if line_start >= hi then
            hi = mid
        else
            local line = fh:read("*l")
            if not line then
                hi = mid
            else
                local next_pos = fh:seek()
                line = strip_cr(line)
                local tab = find(line, "\t", 1, true)
                local line_key = tab and sub(line, 1, tab - 1) or line
                if byte_cmp(line_key, prefix) < 0 then
                    lo = next_pos
                else
                    hi = mid
                end
            end
        end
    end

    if lo >= bd.size then return nil end
    fh:seek("set", lo)
    local plen = #prefix
    local out = {}
    local n = 0
    local scanned = 0
    while scanned < 256 do
        local line = fh:read("*l")
        if not line then break end
        scanned = scanned + 1
        line = strip_cr(line)
        local tab = find(line, "\t", 1, true)
        local line_key = tab and sub(line, 1, tab - 1) or line
        if sub(line_key, 1, plen) ~= prefix then
            break
        end
        local payload = tab and sub(line, tab + 1) or ""
        if not filter_fn or filter_fn(line_key, payload) then
            n = n + 1
            out[n] = { key = line_key, payload = payload }
            if n >= lim then break end
        end
    end
    return n > 0 and out or nil
end

------------------------------------------------------------
-- Compact Lazy Dictionaries (Flat String Storage, O(1) Lookup)
------------------------------------------------------------
local Dicts = {}

local function close_cache_bucket(bucket)
    for _, v in pairs(bucket) do
        if type(v) == "table" and v.is_bsd then
            BinarySearchDict.close(v)
        end
    end
end

function Dicts.clear_cache()
    close_cache_bucket(dict_cache.zh_en)
    close_cache_bucket(dict_cache.en_trans)
    close_cache_bucket(dict_cache.en_expand)
    dict_cache.zh_en = {}
    dict_cache.en_trans = {}
    dict_cache.en_ec = {}
    dict_cache.en_expand = {}
    dict_cache.en_fuzzy = {}
end

local function is_tsv_path(path)
    return type(path) == "string" and sub(path, -4) == ".tsv"
end

-- Load zh_en_full.tsv (disk binary search, 0 RAM) or legacy chinese-english.dict (in-memory).
function Dicts.load_zh_en(path)
    if not path then return nil end
    if is_tsv_path(path) then
        return BinarySearchDict.open(path, { lru_half = 256 })
    end
    local f = io.open(path, "r")
    if not f then return nil end
    local content = f:read("*a")
    f:close()
    if not content then return nil end

    local map = {}
    local pos = 1
    local len = #content
    local entries = 0

    while pos <= len do
        local nl = find(content, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        if line_end >= pos and byte(content, line_end) == 13 then
            line_end = line_end - 1
        end
        if line_end >= pos and byte(content, pos) ~= 35 then -- not '#'
            local tab = find(content, "\t", pos, true)
            if tab and tab <= line_end then
                -- Ignore malformed rows with >1 tab (matches chineseenglish.cpp)
                local tab2 = find(content, "\t", tab + 1, true)
                if not tab2 or tab2 > line_end then
                    local zh = trim(sub(content, pos, tab - 1))
                    local en = trim(sub(content, tab + 1, line_end))
                    if zh ~= "" and en ~= "" then
                        local prev = map[zh]
                        if prev == nil then
                            map[zh] = en
                            entries = entries + 1
                        else
                            map[zh] = prev .. "\n" .. en
                        end
                    end
                end
            end
        end
        if not nl then break end
        pos = nl + 1
    end

    return {
        map = map,
        size = entries,
        path = path,
    }
end

-- Exact lookup returning deduplicated array of English candidates (in file order), or nil.
function Dicts.lookup_zh_en_exact(dict, chinese)
    if not dict or not chinese or chinese == "" then
        return nil
    end
    if dict.is_bsd then
        local payload = BinarySearchDict.get(dict, chinese)
        if not payload or payload == "" then return nil end
        local res = {}
        local seen = {}
        local n = 0
        local pos = 1
        local len = #payload
        while pos <= len do
            local tab = find(payload, "\t", pos, true)
            local item = tab and sub(payload, pos, tab - 1) or sub(payload, pos)
            if item ~= "" and not seen[item] then
                seen[item] = true
                n = n + 1
                res[n] = item
            end
            if not tab then break end
            pos = tab + 1
        end
        return n > 0 and res or nil
    end
    if not dict.map then return nil end
    local raw = dict.map[chinese]
    if not raw then return nil end
    if not find(raw, "\n", 1, true) then
        return { raw }
    end
    local res = {}
    local seen = {}
    local n = 0
    local pos = 1
    local len = #raw
    while pos <= len do
        local nl = find(raw, "\n", pos, true)
        local item = nl and sub(raw, pos, nl - 1) or sub(raw, pos)
        if item ~= "" and not seen[item] then
            seen[item] = true
            n = n + 1
            res[n] = item
        end
        if not nl then break end
        pos = nl + 1
    end
    return n > 0 and res or nil
end

-- Best-match lookup (1:1 port of ChineseEnglishDictionary::lookupBest):
-- 1) exact match
-- 2) strip up to 3 productive particles (的/地/得/们/了/过/着/中)
-- 3) longest dictionary span (>= 2 chars), preferring span followed by 的/地/得
function Dicts.lookup_zh_en_best(dict, chinese)
    if not dict or not chinese or chinese == "" then
        return nil
    end
    local exact = Dicts.lookup_zh_en_exact(dict, chinese)
    if exact then
        return { candidates = exact, matched = chinese, fb = "exact" }
    end

    local normalized = chinese
    for _ = 1, 3 do
        local stripped = false
        for r = 1, #SUFFIX_RULES do
            local rule = SUFFIX_RULES[r]
            local suffix = rule[1]
            local min_chars = rule[2]
            local slen = #suffix
            if #normalized > slen and sub(normalized, -slen) == suffix then
                local base = sub(normalized, 1, #normalized - slen)
                local _, chars = utf8_offsets(base)
                if chars >= min_chars then
                    normalized = base
                    stripped = true
                    local hit = Dicts.lookup_zh_en_exact(dict, normalized)
                    if hit then
                        return { candidates = hit, matched = normalized, fb = "particle" }
                    end
                    break
                end
            end
        end
        if not stripped then break end
    end

    local offsets, chars = utf8_offsets(normalized)
    if not offsets or chars <= 2 then
        return nil
    end

    for length = chars - 1, 2, -1 do
        local first_match = nil
        for start_idx = 1, chars - length + 1 do
            local end_idx = start_idx + length
            local span = sub(normalized, offsets[start_idx], offsets[end_idx] - 1)
            local hit = Dicts.lookup_zh_en_exact(dict, span)
            if hit then
                local match_obj = { candidates = hit, matched = span, fb = "span" }
                if end_idx <= chars then
                    local following = sub(normalized, offsets[end_idx], offsets[end_idx + 1] - 1)
                    if is_attributive_particle(following) then
                        return match_obj
                    end
                end
                if not first_match then
                    first_match = match_obj
                end
            end
        end
        if first_match then
            return first_match
        end
    end

    return nil
end

-- Load en_full.tsv (disk binary search, 0 RAM) or legacy english-translation.dict (in-memory).
-- TSV payload format: phonetic<TAB>label1<TAB>trans1[<TAB>label2<TAB>trans2...]
function Dicts.load_en_trans(path)
    if not path then return nil end
    if is_tsv_path(path) then
        local bd = BinarySearchDict.open(path, { lru_half = 256 })
        if not bd then return nil end
        bd.parsed = {}
        bd.parsed_count = 0
        return bd
    end
    local f = io.open(path, "r")
    if not f then return nil end
    local content = f:read("*a")
    f:close()
    if not content then return nil end

    local map = {}
    local pos = 1
    local len = #content
    local entries = 0

    while pos <= len do
        local nl = find(content, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        if line_end >= pos and byte(content, line_end) == 13 then
            line_end = line_end - 1
        end
        if line_end >= pos and byte(content, pos) ~= 35 then
            local tab = find(content, "\t", pos, true)
            if tab and tab <= line_end then
                local word = normalize_en_word(sub(content, pos, tab - 1))
                if word ~= "" and tab < line_end then
                    local rest = sub(content, tab + 1, line_end)
                    local prev = map[word]
                    if prev == nil then
                        map[word] = rest
                        entries = entries + 1
                    else
                        map[word] = prev .. "\n" .. rest
                    end
                end
            end
        end
        if not nl then break end
        pos = nl + 1
    end

    return {
        map = map,
        parsed = {},
        parsed_count = 0,
        size = entries,
        path = path,
    }
end

local function parse_en_trans_tsv_payload(payload)
    if not payload or payload == "" then return nil end
    local cols = {}
    local n = 0
    local pos = 1
    local len = #payload
    while true do
        local tab = find(payload, "\t", pos, true)
        n = n + 1
        if tab then
            cols[n] = sub(payload, pos, tab - 1)
            pos = tab + 1
        else
            cols[n] = sub(payload, pos)
            break
        end
    end
    local phonetic = trim(cols[1] or "")
    local meanings = {}
    local mcount = 0
    local i = 2
    while i <= n do
        local lbl = trim(cols[i] or "")
        local tr = trim(cols[i + 1] or "")
        if tr ~= "" then
            mcount = mcount + 1
            meanings[mcount] = {
                label = lbl,
                translation = tr,
            }
        end
        i = i + 2
    end
    if mcount == 0 and phonetic == "" then
        return nil
    end
    return {
        meanings = meanings,
        phonetic = phonetic,
    }
end

local function parse_en_trans_raw(raw)
    local meanings = {}
    local seen = {}
    local mcount = 0
    local phonetic = ""

    local pos = 1
    local len = #raw
    while pos <= len do
        local nl = find(raw, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        local row = sub(raw, pos, line_end)

        local label = ""
        local translation = ""
        local row_phonetic = ""

        local t1 = find(row, "\t", 1, true)
        if not t1 then
            translation = trim(row)
        else
            label = trim(sub(row, 1, t1 - 1))
            local t2 = find(row, "\t", t1 + 1, true)
            if not t2 then
                translation = trim(sub(row, t1 + 1))
            else
                translation = trim(sub(row, t1 + 1, t2 - 1))
                row_phonetic = trim(sub(row, t2 + 1))
            end
        end

        if translation ~= "" then
            if phonetic == "" and row_phonetic ~= "" then
                phonetic = row_phonetic
            end
            local dedupe_key = label .. "\0" .. translation
            if not seen[dedupe_key] then
                seen[dedupe_key] = true
                mcount = mcount + 1
                meanings[mcount] = {
                    label = label,
                    translation = translation,
                }
            end
        end

        if not nl then break end
        pos = nl + 1
    end

    if mcount == 0 and phonetic == "" then
        return nil
    end
    return {
        meanings = meanings,
        phonetic = phonetic,
    }
end

function Dicts.has_en_trans(dict, word)
    if not dict or not word or word == "" then return false end
    local key = normalize_en_word(word)
    if key == "" then return false end
    if dict.is_bsd then
        return BinarySearchDict.get(dict, key) ~= nil
    end
    return dict.map ~= nil and dict.map[key] ~= nil
end

function Dicts.lookup_en_trans(dict, word)
    if not dict or not word or word == "" then
        return nil
    end
    local key = normalize_en_word(word)
    if key == "" then return nil end

    local cached = dict.parsed[key]
    if cached ~= nil then
        return cached or nil
    end

    local entry = nil
    if dict.is_bsd then
        local payload = BinarySearchDict.get(dict, key)
        if not payload then return nil end
        entry = parse_en_trans_tsv_payload(payload)
    else
        if not dict.map then return nil end
        local raw = dict.map[key]
        if not raw then return nil end
        entry = parse_en_trans_raw(raw)
    end

    if dict.parsed_count >= 512 then
        dict.parsed = {}
        dict.parsed_count = 0
    end
    dict.parsed[key] = entry or false
    dict.parsed_count = dict.parsed_count + 1
    return entry
end

function Dicts.format_meaning(m)
    if not m or not m.translation or m.translation == "" then
        return ""
    end
    if not m.label or m.label == "" then
        return m.translation
    end
    return m.label .. " " .. m.translation
end

local function compact_single_meaning(text, budget)
    if not text or text == "" then return "" end
    if not budget or budget <= 0 or utf8_display_width(text) <= budget then
        return text
    end
    -- Prefer cutting cleanly at '/' gloss boundaries before character-truncating.
    local slash = find(text, "/", 1, true)
    if slash then
        local best = ""
        local pos = 1
        local len = #text
        while pos <= len do
            local next_slash = find(text, "/", pos, true)
            local seg_end = next_slash and (next_slash - 1) or len
            local cand = sub(text, 1, seg_end)
            if utf8_display_width(cand) <= budget then
                best = cand
            else
                break
            end
            if not next_slash then break end
            pos = next_slash + 1
        end
        if best ~= "" then
            return best
        end
        local first_gloss = sub(text, 1, slash - 1)
        return truncate_utf8_cols(first_gloss, budget)
    end
    return truncate_utf8_cols(text, budget)
end

function Dicts.format_en_comment(entry, max_meanings, max_cols)
    if not entry or not entry.meanings or #entry.meanings == 0 then
        return ""
    end
    local lim = max_meanings or 3
    if lim <= 0 then return "" end
    local count = min(lim, #entry.meanings)
    local budget = (max_cols and max_cols > 0) and (max_cols - 2) or 0
    if budget <= 0 then
        local parts = {}
        for i = 1, count do
            parts[i] = Dicts.format_meaning(entry.meanings[i])
        end
        return "(" .. concat(parts, "；") .. ")"
    end

    local parts = {}
    local used = 0
    local sep_w = 2 -- '；'
    for i = 1, count do
        local m = Dicts.format_meaning(entry.meanings[i])
        if m ~= "" then
            local mw = utf8_display_width(m)
            local need = (i == 1) and mw or (used + sep_w + mw)
            if need <= budget then
                parts[#parts + 1] = m
                used = need
            else
                if #parts == 0 then
                    parts[1] = compact_single_meaning(m, budget)
                end
                break
            end
        end
    end
    if #parts == 0 then return "" end
    return "(" .. concat(parts, "；") .. ")"
end

-- Load en_expand_full.tsv (disk binary search, 0 RAM) or legacy english-expansion.dict (in-memory).
-- TSV payload format: val1<TAB>lbl1[<TAB>val2<TAB>lbl2...]
function Dicts.load_en_expand(path)
    if not path then return nil end
    if is_tsv_path(path) then
        return BinarySearchDict.open(path, { lru_half = 256 })
    end
    local f = io.open(path, "r")
    if not f then return nil end
    local content = f:read("*a")
    f:close()
    if not content then return nil end

    local map = {}
    local phrase_prefixes = {}
    local phrase_seen = {}
    local pos = 1
    local len = #content
    local entries = 0

    while pos <= len do
        local nl = find(content, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        if line_end >= pos and byte(content, line_end) == 13 then
            line_end = line_end - 1
        end
        if line_end >= pos and byte(content, pos) ~= 35 then
            local t1 = find(content, "\t", pos, true)
            if t1 and t1 <= line_end then
                local t2 = find(content, "\t", t1 + 1, true)
                if t2 and t2 < line_end and t1 > pos and t2 > t1 + 1 then
                    local raw_src = sub(content, pos, t1 - 1)
                    local src
                    local b_first = byte(raw_src, 1)
                    local b_last = byte(raw_src, #raw_src)
                    if b_first ~= 32 and b_last ~= 32 and not find(raw_src, "  ", 1, true) then
                        src = lower(raw_src)
                    else
                        src = normalize_en_phrase(raw_src)
                    end
                    if src ~= "" then
                        local row = sub(content, t1 + 1, line_end)
                        local prev = map[src]
                        if prev == nil then
                            map[src] = row
                            entries = entries + 1
                        else
                            map[src] = prev .. "\n" .. row
                        end
                        -- Multi-word abbreviation phrase prefix index (matches englishexpansion.cpp).
                        -- Check UTF-8 lead bytes of "缩" (0xE7 0xBC 0xA9) directly at t2+1 to avoid allocation.
                        local lb1 = byte(content, t2 + 1)
                        if lb1 == 0xE7 and sub(content, t2 + 1, t2 + 3) == "缩"
                            and find(src, " ", 1, true) and not phrase_seen[src]
                        then
                            phrase_seen[src] = true
                            local sp = find(src, " ", 1, true)
                            while sp do
                                local pfx = sub(src, 1, sp - 1)
                                local list = phrase_prefixes[pfx]
                                if not list then
                                    phrase_prefixes[pfx] = { src }
                                else
                                    list[#list + 1] = src
                                end
                                sp = find(src, " ", sp + 1, true)
                            end
                            local list = phrase_prefixes[src]
                            if not list then
                                phrase_prefixes[src] = { src }
                            else
                                list[#list + 1] = src
                            end
                        end
                    end
                end
            end
        end
        if not nl then break end
        pos = nl + 1
    end

    return {
        map = map,
        phrase_prefixes = phrase_prefixes,
        size = entries,
        path = path,
    }
end

function Dicts.has_en_expand(dict, source)
    if not dict or not source or source == "" then return false end
    local key = normalize_en_phrase(source)
    if key == "" then return false end
    if dict.is_bsd then
        return BinarySearchDict.get(dict, key) ~= nil
    end
    return dict.map ~= nil and dict.map[key] ~= nil
end

function Dicts.lookup_en_expand(dict, source)
    if not dict or not source or source == "" then
        return nil
    end
    local key = normalize_en_phrase(source)
    if key == "" then return nil end

    if dict.is_bsd then
        local payload = BinarySearchDict.get(dict, key)
        if not payload or payload == "" then return nil end
        local cols = {}
        local cn = 0
        local pos = 1
        while true do
            local tab = find(payload, "\t", pos, true)
            cn = cn + 1
            if tab then
                cols[cn] = sub(payload, pos, tab - 1)
                pos = tab + 1
            else
                cols[cn] = sub(payload, pos)
                break
            end
        end
        local res = {}
        local seen = {}
        local n = 0
        local i = 1
        while i + 1 <= cn do
            local val = trim(cols[i] or "")
            local lbl = trim(cols[i + 1] or "")
            if val ~= "" and lbl ~= "" and not seen[val] then
                seen[val] = true
                n = n + 1
                res[n] = { value = val, label = lbl }
            end
            i = i + 2
        end
        return n > 0 and res or nil
    end

    if not dict.map then return nil end
    local raw = dict.map[key]
    if not raw then return nil end

    local res = {}
    local seen = {}
    local n = 0
    local pos = 1
    local len = #raw
    while pos <= len do
        local nl = find(raw, "\n", pos, true)
        local row = nl and sub(raw, pos, nl - 1) or sub(raw, pos)
        local t = find(row, "\t", 1, true)
        if t then
            local val = trim(sub(row, 1, t - 1))
            local lbl = trim(sub(row, t + 1))
            if val ~= "" and lbl ~= "" and not seen[val] then
                seen[val] = true
                n = n + 1
                res[n] = { value = val, label = lbl }
            end
        end
        if not nl then break end
        pos = nl + 1
    end
    return n > 0 and res or nil
end

function Dicts.complete_en_phrase(dict, prefix, maximum)
    if not dict or not prefix or prefix == "" then
        return nil
    end
    local lim = maximum or 5
    if lim <= 0 then return nil end
    local key = normalize_en_phrase(prefix)
    if key == "" then return nil end

    if dict.is_bsd then
        local hits = BinarySearchDict.scan_prefix(dict, key .. " ", lim, function(_, payload)
            return find(payload, "\t缩", 1, true) ~= nil
        end)
        if not hits then return nil end
        local res = {}
        for i = 1, #hits do
            local p = hits[i].payload
            local t1 = find(p, "\t", 1, true)
            local hint = t1 and trim(sub(p, 1, t1 - 1)) or ""
            res[i] = { phrase = hits[i].key, hint = hint }
        end
        return #res > 0 and res or nil
    end

    if not dict.phrase_prefixes then return nil end
    local phrases = dict.phrase_prefixes[key]
    if not phrases then return nil end

    local res = {}
    local n = 0
    for i = 1, #phrases do
        local phrase = phrases[i]
        if phrase ~= key then
            local hint = ""
            local exps = Dicts.lookup_en_expand(dict, phrase)
            if exps and exps[1] then
                hint = exps[1].value
            end
            n = n + 1
            res[n] = { phrase = phrase, hint = hint }
            if n >= lim then break end
        end
    end
    return n > 0 and res or nil
end

-- Compact high-frequency English word -> tier (1=core, 2=common, 3=medium) set,
-- loaded LAZILY only when fuzzy typo fallback is triggered (~3 MB RAM, <2ms OSA<=2 probes).
function Dicts.load_en_fuzzy(path)
    if not path then return nil end
    local f = io.open(path, "r")
    if not f then return nil end
    local content = f:read("*a")
    f:close()
    if not content then return nil end

    local map = {}
    local pos = 1
    local len = #content
    local entries = 0
    while pos <= len do
        local nl = find(content, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        if line_end >= pos and byte(content, line_end) == 13 then
            line_end = line_end - 1
        end
        if line_end >= pos then
            local tab = find(content, "\t", pos, true)
            if tab and tab < line_end then
                local w = sub(content, pos, tab - 1)
                local tier = tonumber(sub(content, tab + 1, line_end)) or 3
                map[w] = tier
                entries = entries + 1
            else
                local w = sub(content, pos, line_end)
                if w ~= "" then
                    map[w] = 3
                    entries = entries + 1
                end
            end
        end
        if not nl then break end
        pos = nl + 1
    end
    return {
        map = map,
        size = entries,
        path = path,
    }
end

-- Load lua/data/english_chinese.txt: english<TAB>meaning1[<TAB>meaning2...]
-- Used lazily as a secondary fallback when dicts/english-translation.dict misses.
-- Deduplicates repeated meanings and demotes periodic-table header entries (lines <= 85)
-- behind main-body entries for the same word (e.g. "be" -> "是/铍", "os" -> "操作系统/锇").
function Dicts.load_en_ec(path)
    if not path then return nil end
    local f = io.open(path, "r")
    if not f then return nil end
    local content = f:read("*a")
    f:close()
    if not content then return nil end

    local map = {}
    local header_only = {}
    local pos = 1
    local len = #content
    local entries = 0
    local line_no = 0

    local function append_unique_gloss(existing, addition)
        if existing == addition then return existing end
        if find("/" .. existing .. "/", "/" .. addition .. "/", 1, true) then
            return existing
        end
        return existing .. "/" .. addition
    end

    while pos <= len do
        line_no = line_no + 1
        local nl = find(content, "\n", pos, true)
        local line_end = nl and (nl - 1) or len
        if line_end >= pos and byte(content, line_end) == 13 then
            line_end = line_end - 1
        end
        if line_end >= pos and byte(content, pos) ~= 35 then
            local tab = find(content, "\t", pos, true)
            if tab and tab < line_end then
                local word = normalize_en_word(sub(content, pos, tab - 1))
                if word ~= "" then
                    local rest = trim(sub(content, tab + 1, line_end))
                    if rest ~= "" then
                        if find(rest, "\t", 1, true) then
                            rest = gsub(rest, "\t+", "/")
                        end
                        local prev = map[word]
                        if prev == nil then
                            map[word] = rest
                            entries = entries + 1
                            if line_no <= EC_HEADER_ELEMENT_MAX_LINE then
                                header_only[word] = true
                            end
                        else
                            if header_only[word] and line_no > EC_HEADER_ELEMENT_MAX_LINE then
                                -- Main-body entry overrides periodic-table header ordering.
                                header_only[word] = nil
                                map[word] = append_unique_gloss(rest, prev)
                            else
                                map[word] = append_unique_gloss(prev, rest)
                            end
                        end
                    end
                end
            end
        end
        if not nl then break end
        pos = nl + 1
    end

    return {
        map = map,
        parsed = {},
        parsed_count = 0,
        size = entries,
        path = path,
    }
end

function Dicts.lookup_en_ec(dict, word)
    if not dict or not dict.map or not word or word == "" then
        return nil
    end
    local key = normalize_en_word(word)
    if key == "" then return nil end

    local cached = dict.parsed[key]
    if cached ~= nil then
        return cached or nil
    end

    local raw = dict.map[key]
    if not raw or raw == "" then
        return nil
    end

    local entry = {
        meanings = {
            {
                label = "",
                translation = raw,
            },
        },
        phonetic = "",
    }
    if dict.parsed_count >= 512 then
        dict.parsed = {}
        dict.parsed_count = 0
    end
    dict.parsed[key] = entry
    dict.parsed_count = dict.parsed_count + 1
    return entry
end

-- Lazy per-process loader with negative-cache guard against missing files.
local function get_dict(s, kind)
    local loaded_key = "_dict_" .. kind
    local local_ref = s[loaded_key]
    if local_ref ~= nil then
        return local_ref or nil
    end

    local path = resolve_dict_path(DICT_FILES[kind], s.cfg, s.opts)
    if not path then
        s[loaded_key] = false
        return nil
    end

    local cache_bucket = dict_cache[kind]
    local cached = cache_bucket[path]
    if cached ~= nil then
        s[loaded_key] = cached or false
        return cached or nil
    end

    local loaded = nil
    if kind == "zh_en" then
        loaded = Dicts.load_zh_en(path)
    elseif kind == "en_trans" then
        loaded = Dicts.load_en_trans(path)
    elseif kind == "en_ec" then
        loaded = Dicts.load_en_ec(path)
    elseif kind == "en_expand" then
        loaded = Dicts.load_en_expand(path)
    elseif kind == "en_fuzzy" then
        loaded = Dicts.load_en_fuzzy(path)
    end

    cache_bucket[path] = loaded or false
    s[loaded_key] = loaded or false
    return loaded
end

-- Lookup English translation in en_trans first; lazily fall back to english_chinese.txt
-- ONLY when legacy (non-BSD) en_trans is used (en_full.tsv already merges english_chinese.txt).
-- Returns entry, source_tag ("en_trans" | "ec_txt" | nil).
local function lookup_en_trans_with_fallback(s, word)
    local et_dict = get_dict(s, "en_trans")
    if et_dict then
        local entry = Dicts.lookup_en_trans(et_dict, word)
        if entry then
            return entry, "en_trans"
        end
        if et_dict.is_bsd then
            return nil, nil
        end
    end
    local ec_dict = get_dict(s, "en_ec")
    if ec_dict then
        local entry = Dicts.lookup_en_ec(ec_dict, word)
        if entry then
            return entry, "ec_txt"
        end
    end
    return nil, nil
end

-- Compact single-line gloss without outer parentheses, bounded to max_cols.
local function brief_gloss_text(entry, max_cols)
    if not entry or not entry.meanings or #entry.meanings == 0 then
        return ""
    end
    local formatted = Dicts.format_en_comment(entry, 1, max_cols or 24)
    if #formatted >= 2 and sub(formatted, 1, 1) == "(" and sub(formatted, -1) == ")" then
        return sub(formatted, 2, -2)
    end
    return formatted
end

-- Reject obscure abbreviations / bare proper-noun place-name entries with no phonetic
-- (e.g. ECDICT "fule -> n. 富乐（地名）") from bogus decompounding or disk fuzzy hits.
local function is_obscure_entry(entry)
    if not entry or not entry.meanings or #entry.meanings == 0 then
        return true
    end
    local m1 = entry.meanings[1]
    local lbl = m1.label or ""
    local tr = m1.translation or ""
    if lbl == "abbr." or lbl == "人名." or lbl == "地名." then
        return true
    end
    if not entry.phonetic or entry.phonetic == "" then
        if find(tr, "人名", 1, true) or find(tr, "地名", 1, true) or find(tr, "姓氏", 1, true) then
            return true
        end
    end
    return false
end

-- Extract the first clean bare gloss term (without POS prefix) for compact tagged comments.
local function first_bare_gloss(entry)
    if not entry or not entry.meanings or #entry.meanings == 0 then
        return ""
    end
    local tr = trim(entry.meanings[1].translation or "")
    if tr == "" then return "" end
    local slash = find(tr, "/", 1, true)
    if slash then
        tr = trim(sub(tr, 1, slash - 1))
    end
    local stripped = trim(gsub(tr, "[（%(].-$", ""))
    if stripped ~= "" then
        tr = stripped
    end
    return tr
end

-- Format a compact tagged fallback comment like "(pre+boot·启动)" or "(state+full)"
-- without ever chopping the English tag itself into "(xxxxxxx…)" or emitting 1-char stubs.
local function format_tagged_comment(tag, entry, max_cols, gloss_cmt_fn, fallback_tag)
    local inner_budget = (max_cols and max_cols > 0) and (max_cols - 2) or 18
    local tag_w = utf8_display_width(tag)
    if tag_w > inner_budget then
        local g = gloss_cmt_fn and gloss_cmt_fn(entry) or ""
        if g ~= "" then
            return g
        end
        return fallback_tag or ""
    end
    local avail = inner_budget - tag_w - 1 -- 1 col for '·'
    if avail >= 4 then
        local bg = first_bare_gloss(entry)
        if bg ~= "" and utf8_display_width(bg) <= avail then
            return "(" .. tag .. "·" .. bg .. ")"
        end
    end
    return "(" .. tag .. ")"
end

------------------------------------------------------------
-- Generic English Fallback Algorithms (Zero Hardcoding, <4 MB Lazy RAM, <5ms)
------------------------------------------------------------
-- Fast OSA<=1 neighborhood hash lookup (<0.5ms), escalating to OSA<=2 / 2-char completion
-- ONLY when Stage A finds 0 hits. Uses compact lazy en_fuzzy_vocab.txt (~50-65k words, ~3 MB)
-- when disk-backed en_full.tsv is active, or legacy in-memory maps in synthetic test mode.
local function find_fuzzy_en_candidates(s, raw_word, max_results, exclude_set)
    local w = normalize_en_word(raw_word)
    local lw = #w
    if lw < 3 or not is_pure_ascii_alpha(w) then
        return nil
    end
    local lim = max_results or 7
    if lim <= 0 then return nil end

    local et_dict = get_dict(s, "en_trans")
    local ee_dict = get_dict(s, "en_expand")
    local fz_dict = get_dict(s, "en_fuzzy")
    local fz_map = fz_dict and fz_dict.map or nil
    local et_map = (et_dict and not et_dict.is_bsd) and et_dict.map or nil
    local ec_dict = (not fz_map and not (et_dict and et_dict.is_bsd)) and get_dict(s, "en_ec") or nil
    local ec_map = ec_dict and ec_dict.map or nil
    local ee_map = (ee_dict and not ee_dict.is_bsd) and ee_dict.map or nil

    if not fz_map and not et_map and not ec_map then
        return nil
    end

    local hits = {}
    local hit_count = 0
    local seen = { [w] = true }
    if exclude_set then
        for k, v in pairs(exclude_set) do
            if v then seen[k] = true end
        end
    end

    local b1_w = byte(w, 1)

    local function probe_in_vocab(cand)
        if fz_map then
            local t = fz_map[cand]
            if t then return t end
            return nil
        end
        if et_map and et_map[cand] ~= nil then return 1 end
        if ec_map and ec_map[cand] ~= nil then return 3 end
        return nil
    end

    local function add_hit(cand, dist_score)
        if seen[cand] then return end
        local freq_tier = probe_in_vocab(cand)
        if not freq_tier then return end
        seen[cand] = true
        local same_first = (byte(cand, 1) == b1_w) and 0 or 1
        hit_count = hit_count + 1
        hits[hit_count] = {
            word = cand,
            dist = dist_score,
            freq_tier = freq_tier,
            same_first = same_first,
            len_diff = abs(#cand - lw),
        }
    end

    -- Stage A: direct OSA=1 neighborhood probe against O(1) hash map (<0.5ms).
    -- A1. Deletions (L probes)
    if lw >= 4 then
        for i = 1, lw do
            local cand = sub(w, 1, i - 1) .. sub(w, i + 1)
            add_hit(cand, 1.0)
        end
    end
    -- A2. Adjacent transpositions (L-1 probes)
    for i = 1, lw - 1 do
        if byte(w, i) ~= byte(w, i + 1) then
            local cand = sub(w, 1, i - 1) .. sub(w, i + 1, i + 1) .. sub(w, i, i) .. sub(w, i + 2)
            add_hit(cand, 1.0)
        end
    end
    -- A3. Single substitutions (25*L probes)
    for i = 1, lw do
        local orig_b = byte(w, i)
        local pfx = sub(w, 1, i - 1)
        local sfx = sub(w, i + 1)
        for c = 97, 122 do
            if c ~= orig_b then
                add_hit(pfx .. char(c) .. sfx, 1.0)
            end
        end
    end
    -- A4. Single insertions (26*(L+1) probes)
    for i = 1, lw + 1 do
        local pfx = sub(w, 1, i - 1)
        local sfx = sub(w, i)
        for c = 97, 122 do
            add_hit(pfx .. char(c) .. sfx, 1.0)
        end
    end

    -- A5. Bounded O(L) disk-dict OSA=1 supplement for valid technical/general words in
    --     773k en_full.tsv that are outside the 64k RAM en_fuzzy_vocab (e.g. stateful).
    --     At most (2L - 1 + 25) <= 64 binary searches (<0.8ms), zero extra RAM.
    if fz_map and et_dict and et_dict.is_bsd and lw >= 5 and lw <= 20 then
        local function add_disk_hit(cand, dist_score)
            if seen[cand] or #cand < 5 then return end
            local entry = Dicts.lookup_en_trans(et_dict, cand)
            if not entry or is_obscure_entry(entry) then return end
            local has_ph = (entry.phonetic and entry.phonetic ~= "")
            local has_ee = (ee_dict ~= nil and Dicts.has_en_expand(ee_dict, cand))
            if not has_ph and not has_ee then return end
            seen[cand] = true
            local same_first = (byte(cand, 1) == b1_w) and 0 or 1
            hit_count = hit_count + 1
            hits[hit_count] = {
                word = cand,
                dist = dist_score,
                freq_tier = 4, -- strictly below core/common/medium RAM tiers 1-3
                same_first = same_first,
                len_diff = abs(#cand - lw),
            }
        end

        -- Deletions (L probes, e.g. statefule -> stateful, statefull -> stateful)
        for i = 1, lw do
            add_disk_hit(sub(w, 1, i - 1) .. sub(w, i + 1), 1.0)
        end
        -- Adjacent transpositions (L-1 probes, e.g. stateflu -> stateful)
        for i = 1, lw - 1 do
            if byte(w, i) ~= byte(w, i + 1) then
                add_disk_hit(sub(w, 1, i - 1) .. sub(w, i + 1, i + 1) .. sub(w, i, i) .. sub(w, i + 2), 1.0)
            end
        end
        -- Trailing 1-char substitution (25 probes, e.g. statefuk -> stateful)
        local pfx_last = sub(w, 1, lw - 1)
        local orig_last = byte(w, lw)
        for c = 97, 122 do
            if c ~= orig_last then
                add_disk_hit(pfx_last .. char(c), 1.0)
            end
        end
    end

    -- Stage B: O(1) hash probes for OSA=2 & 2-char prefix completion
    -- ONLY when Stage A found 0 hits (~1-2 ms).
    if hit_count == 0 and lw >= 4 then
        -- B1. Double deletions (C(L,2) probes, e.g. obboot -> boot)
        if lw >= 5 then
            for i = 1, lw - 1 do
                local p1 = sub(w, 1, i - 1)
                for j = i + 1, lw do
                    add_hit(p1 .. sub(w, i + 1, j - 1) .. sub(w, j + 1), 2.0)
                end
            end
        end

        -- B2. One deletion + one adjacent transposition (L*(L-2) probes)
        if lw >= 5 then
            for i = 1, lw do
                local d1 = sub(w, 1, i - 1) .. sub(w, i + 1)
                local ld = lw - 1
                for j = 1, ld - 1 do
                    if byte(d1, j) ~= byte(d1, j + 1) then
                        add_hit(sub(d1, 1, j - 1) .. sub(d1, j + 1, j + 1) .. sub(d1, j, j) .. sub(d1, j + 2), 2.0)
                    end
                end
            end
        end

        -- B3. One deletion + one substitution (capped to lw <= 12)
        if lw >= 5 and lw <= 12 then
            for i = 1, lw do
                local d1 = sub(w, 1, i - 1) .. sub(w, i + 1)
                local ld = lw - 1
                for j = 1, ld do
                    local orig_b = byte(d1, j)
                    local pfx = sub(d1, 1, j - 1)
                    local sfx = sub(d1, j + 1)
                    local score = (j == 1 and i == 1) and 2.2 or 2.0
                    for c = 97, 122 do
                        if c ~= orig_b then
                            add_hit(pfx .. char(c) .. sfx, score)
                        end
                    end
                end
            end
        end

        -- B4. Leading 2-letter substitution (676 probes, e.g. obboot -> reboot)
        if lw >= 5 then
            local tail = sub(w, 3)
            for c1 = 97, 122 do
                local ch1 = char(c1)
                local sc = (c1 == b1_w) and 2.0 or 2.2
                for c2 = 97, 122 do
                    add_hit(ch1 .. char(c2) .. tail, sc)
                end
            end
        end

        -- B5. Trailing 2-letter completion (676 probes, e.g. onboa -> onboard)
        if lw >= 4 then
            for c1 = 97, 122 do
                local w1 = w .. char(c1)
                for c2 = 97, 122 do
                    add_hit(w1 .. char(c2), 1.6)
                end
            end
        end
    end

    if hit_count == 0 then
        return nil
    end

    -- Coarse pre-sort on zero-I/O signals before enriching only the top <= 18 candidates from disk.
    sort(hits, function(a, b)
        if a.dist ~= b.dist then return a.dist < b.dist end
        if a.freq_tier ~= b.freq_tier then return a.freq_tier < b.freq_tier end
        if a.same_first ~= b.same_first then return a.same_first < b.same_first end
        if a.len_diff ~= b.len_diff then return a.len_diff < b.len_diff end
        return byte_cmp(a.word, b.word) < 0
    end)

    local enrich_n = min(hit_count, (lim * 2 > 16) and (lim * 2) or 16)
    local enriched = {}
    for i = 1, enrich_n do
        local h = hits[i]
        local entry, src_tag = lookup_en_trans_with_fallback(s, h.word)
        local has_ph = (entry and entry.phonetic and entry.phonetic ~= "") and 1 or 0
        local has_exp
        if ee_map then
            has_exp = (ee_map[h.word] ~= nil) and 1 or 0
        else
            has_exp = (ee_dict and Dicts.has_en_expand(ee_dict, h.word)) and 1 or 0
        end
        local m_cnt = (entry and entry.meanings) and #entry.meanings or 0
        h.entry = entry
        h.src_tag = src_tag
        h.tier = (src_tag == "en_trans") and (has_ph == 1 and 0 or 1) or 2
        h.common_score = (4 - h.freq_tier) * 5 + has_exp * 4 + min(m_cnt, 3)
        enriched[i] = h
    end

    sort(enriched, function(a, b)
        if a.dist ~= b.dist then return a.dist < b.dist end
        if a.freq_tier ~= b.freq_tier then return a.freq_tier < b.freq_tier end
        if a.tier ~= b.tier then return a.tier < b.tier end
        if a.common_score ~= b.common_score then return a.common_score > b.common_score end
        if a.same_first ~= b.same_first then return a.same_first < b.same_first end
        if a.len_diff ~= b.len_diff then return a.len_diff < b.len_diff end
        return byte_cmp(a.word, b.word) < 0
    end)

    if enrich_n > lim then
        local trimmed = {}
        for i = 1, lim do
            trimmed[i] = enriched[i]
        end
        return trimmed, hit_count
    end
    return enriched, hit_count
end

-- Check whether a candidate variant exists in any English dictionary.
local function probe_en_variant(s, ee_dict, variant)
    if not variant or variant == "" then return nil end
    local exps = ee_dict and Dicts.lookup_en_expand(ee_dict, variant) or nil
    local trans, trans_src = lookup_en_trans_with_fallback(s, variant)
    local comps = nil
    if (not exps or #exps == 0) and ee_dict then
        comps = Dicts.complete_en_phrase(ee_dict, variant, s.cfg.en_expand_max_candidates)
    end
    if (exps and #exps > 0) or (comps and #comps > 0) or trans then
        return {
            variant = variant,
            expansions = exps,
            completions = comps,
            trans = trans,
            trans_src = trans_src,
        }
    end
    return nil
end

-- Level 1a: hyphen / underscore / whitespace normalization (e.g. onboot <-> on-boot / on boot).
local function try_normalize_en_variant(s, ee_dict, clean_source)
    local norm = normalize_en_phrase(clean_source)
    if norm == "" then return nil end

    local tried = { [norm] = true }
    local function try_one(cand)
        if not cand or cand == "" or tried[cand] then return nil end
        tried[cand] = true
        return probe_en_variant(s, ee_dict, cand)
    end

    if find(norm, "[-_]", 1) then
        local hit = try_one((gsub(norm, "[-_]+", "")))
            or try_one(normalize_en_phrase(gsub(norm, "[-_]+", " ")))
            or try_one((gsub(norm, "_+", "-")))
        if hit then return hit end
    end

    if find(norm, " ", 1, true) then
        local hit = try_one((gsub(norm, " +", "-")))
            or try_one((gsub(norm, " +", "")))
        if hit then return hit end
    end

    -- Pure alphabetic word >= 5: probe single hyphen / space insertion (O(L) hash checks).
    if #norm >= 5 and is_pure_ascii_alpha(norm) then
        local len = #norm
        for i = 2, len - 2 do
            local left = sub(norm, 1, i)
            local right = sub(norm, i + 1)
            local hit = try_one(left .. "-" .. right) or try_one(left .. " " .. right)
            if hit then return hit end
        end
    end

    return nil
end

-- Level 1b: generic English inflectional / derivational stem reduction (zero hardcoding).
-- Examples: onboarding -> onboard, benchmarking -> benchmark, retried -> retry, proxies -> proxy.
local function generate_en_stems(w)
    local lw = #w
    if lw < 4 or not is_pure_ascii_alpha(w) then
        return nil
    end
    local out = {}
    local seen = { [w] = true }
    local n = 0
    local function add(stem)
        if stem and #stem >= 3 and not seen[stem] then
            seen[stem] = true
            n = n + 1
            out[n] = stem
        end
    end

    local function undouble(stem)
        local ls = #stem
        if ls >= 4 then
            local b_last = byte(stem, ls)
            if b_last == byte(stem, ls - 1) and b_last ~= 115 and b_last ~= 108 then -- skip -ss/-ll
                return sub(stem, 1, ls - 1)
            end
        end
        return nil
    end

    -- -ing (len >= 6): onboarding -> onboard, caching -> cache, logging -> log
    if lw >= 6 and sub(w, -3) == "ing" then
        local base = sub(w, 1, lw - 3)
        add(base)
        add(undouble(base))
        add(base .. "e")
        if #base >= 2 and sub(base, -1) == "y" then
            add(sub(base, 1, #base - 1) .. "ie")
        end
    end
    -- -ied / -ies (len >= 6): retried -> retry, proxies -> proxy
    if lw >= 6 and (sub(w, -3) == "ied" or sub(w, -3) == "ies") then
        add(sub(w, 1, lw - 3) .. "y")
    end
    -- -ed (len >= 5): onboarded -> onboard, cached -> cache, logged -> log
    if lw >= 5 and sub(w, -2) == "ed" then
        local base = sub(w, 1, lw - 2)
        add(base)
        add(sub(w, 1, lw - 1)) -- strip -d (keep trailing -e)
        add(undouble(base))
    end
    -- -es (len >= 5): patches -> patch, caches -> cache
    if lw >= 5 and sub(w, -2) == "es" then
        add(sub(w, 1, lw - 2))
        add(sub(w, 1, lw - 1))
    end
    -- -s (len >= 4, skip -ss): onboards -> onboard
    if lw >= 4 and sub(w, -1) == "s" and sub(w, -2) ~= "ss" then
        add(sub(w, 1, lw - 1))
    end
    -- -er / -or (len >= 6): onboarder -> onboard, router -> route, logger -> log
    if lw >= 6 and (sub(w, -2) == "er" or sub(w, -2) == "or") then
        local base = sub(w, 1, lw - 2)
        add(base)
        add(sub(w, 1, lw - 1))
        add(undouble(base))
        if sub(base, -1) == "i" and #base >= 4 then
            add(sub(base, 1, #base - 1) .. "y")
        end
    end
    -- -ly (len >= 6): lazily -> lazy, safely -> safe
    if lw >= 6 and sub(w, -2) == "ly" then
        local base = sub(w, 1, lw - 2)
        if sub(base, -1) == "i" and #base >= 4 then
            add(sub(base, 1, #base - 1) .. "y")
        end
        add(base)
        add(base .. "e")
    end
    -- Productive derivational suffixes (len >= 7): -ization/-isation/-ment/-ness/-able/-ible/-ize/-ise
    if lw >= 7 then
        local deriv = { "ization", "isation", "ment", "ness", "able", "ible", "ize", "ise" }
        for i = 1, #deriv do
            local sfx = deriv[i]
            local sl = #sfx
            if lw - sl >= 3 and sub(w, -sl) == sfx then
                local base = sub(w, 1, lw - sl)
                add(base)
                add(base .. "e")
                if sub(base, -1) == "i" and #base >= 4 then
                    add(sub(base, 1, #base - 1) .. "y")
                end
            end
        end
    end

    return n > 0 and out or nil
end

local function try_stem_en_variant(s, ee_dict, clean_source)
    local w = normalize_en_word(clean_source)
    local stems = generate_en_stems(w)
    if not stems then return nil end
    for i = 1, #stems do
        local hit = probe_en_variant(s, ee_dict, stems[i])
        if hit then
            hit.is_stem = true
            return hit
        end
    end
    return nil
end

-- Level 2: generic two-word / productive-prefix decompounding (len >= 5, pure letters).
-- Guards short 3-letter pieces against obscure abbreviations in 773k ECDICT (e.g. def+aut).
local function try_decompound_en(s, ee_dict, word)
    local w = normalize_en_word(word)
    local lw = #w
    if lw < 5 or not is_pure_ascii_alpha(w) then
        return nil
    end

    local et_dict = get_dict(s, "en_trans")
    local ec_dict = (not (et_dict and et_dict.is_bsd)) and get_dict(s, "en_ec") or nil
    local ec_map = ec_dict and ec_dict.map or nil
    local fz_dict = get_dict(s, "en_fuzzy")
    local fz_map = fz_dict and fz_dict.map or nil

    local function is_substantive_piece(piece, entry, in_ee)
        if entry and is_obscure_entry(entry) then
            return false
        end
        if #piece >= 4 then
            if fz_map then
                -- Production 773k ECDICT mode: require either membership in frequency-verified
                -- en_fuzzy_vocab or an entry with explicit phonetic & non-obscure gloss.
                -- Prevents bogus splits on obscure place names/surnames (e.g. state+fule).
                if fz_map[piece] ~= nil then
                    return true
                end
                if entry and entry.phonetic and entry.phonetic ~= "" then
                    return true
                end
                return false
            end
            if in_ee then return true end
            if entry and entry.phonetic and entry.phonetic ~= "" then return true end
            if entry and entry.meanings and #entry.meanings > 0 then
                return true
            end
            return false
        end
        -- 3-letter piece (when not a known productive prefix): must be a real common word
        -- with phonetic + non-abbreviation meaning or morphological expansion.
        if in_ee then return true end
        if entry and entry.phonetic and entry.phonetic ~= "" and entry.meanings and #entry.meanings > 0 then
            return true
        end
        return false
    end

    local best = nil
    for i = 2, lw - 3 do
        local left = sub(w, 1, i)
        local right = sub(w, i + 1)
        local r_in_et = et_dict ~= nil and Dicts.has_en_trans(et_dict, right)
        local r_in_ec = (not r_in_et) and (ec_map ~= nil and ec_map[right] ~= nil)
        local r_in_ee = ee_dict ~= nil and Dicts.has_en_expand(ee_dict, right)

        if r_in_et or r_in_ec or r_in_ee then
            local l_is_prefix = (COMMON_PREFIXES[left] ~= nil)
            local l_in_et = (not l_is_prefix and #left >= 3 and et_dict ~= nil) and Dicts.has_en_trans(et_dict, left) or false
            local l_in_ec = (not l_is_prefix and not l_in_et and #left >= 3 and ec_map ~= nil) and (ec_map[left] ~= nil) or false
            -- Guard 2-letter left segments strictly against spurious element/abbrev splits (e.g. ob+boot).
            local left_ok = l_is_prefix or (#left >= 3 and (l_in_et or l_in_ec))

            if left_ok then
                local r_entry, r_src = lookup_en_trans_with_fallback(s, right)
                local r_ok = is_substantive_piece(right, r_entry, r_in_ee)
                local l_entry, l_src = nil, nil
                local l_ok = l_is_prefix
                if not l_ok and #left >= 3 then
                    l_entry, l_src = lookup_en_trans_with_fallback(s, left)
                    local l_in_ee = ee_dict ~= nil and Dicts.has_en_expand(ee_dict, left)
                    l_ok = is_substantive_piece(left, l_entry, l_in_ee)
                end

                if r_ok and l_ok then
                    local score = 0
                    if r_in_et then
                        score = score + 50
                        if r_entry and r_entry.phonetic and r_entry.phonetic ~= "" then
                            score = score + 15
                        end
                    elseif r_in_ec then
                        score = score + 25
                    else
                        score = score + 10
                    end
                    if r_in_ee then
                        score = score + 12
                    end
                    if #left >= 3 and l_in_et then
                        score = score + 38
                    elseif l_is_prefix then
                        score = score + 32
                    elseif #left >= 3 and l_in_ec then
                        score = score + 18
                    end
                    -- Prefer longer, substantive right-hand stems (head-final English compounds).
                    score = score + #right * 4
                    if #left >= 3 then
                        score = score + min(#left, 5) * 2
                    end

                    if not best or score > best.score then
                        if not l_entry and #left >= 3 then
                            l_entry, l_src = lookup_en_trans_with_fallback(s, left)
                        end
                        best = {
                            left = left,
                            right = right,
                            score = score,
                            l_is_prefix = l_is_prefix,
                            l_entry = l_entry,
                            l_src = l_src,
                            r_entry = r_entry,
                            r_src = r_src,
                        }
                    end
                end
            end
        end
    end

    return best
end

------------------------------------------------------------
-- Diagnostic Lookup Property Bridge (semicolon_translator -> diagnostic_logger)
------------------------------------------------------------
local function sanitize_prop_field(v)
    if v == nil then return "" end
    local str = tostring(v)
    if str == "" then return "" end
    return (gsub(str, "[\t\r\n]+", " "))
end

local function publish_diag_lookup(ctx, ov)
    if not ctx or not ctx.set_property or not ov then return end
    local payload = concat({
        tostring(ov.lookup_seq or 0),
        sanitize_prop_field(ov.mode or "miss"),
        sanitize_prop_field(ov.clean_source or trim(ov.source or "")),
        sanitize_prop_field(ov.matched or ""),
        sanitize_prop_field(ov.fb or "none"),
        tostring(ov.cnt or 0),
        tostring(ov.tot or 0),
        tostring(ov.ph or 0),
        tostring(ov.mn or 0),
        sanitize_prop_field(ov.input or ""),
    }, "\t")
    pcall(ctx.set_property, ctx, DIAG_LOOKUP_PROPERTY, payload)
end

local function publish_diag_lookup_exit(ctx, ov, reason, exit_key, sel_text, sel_rank)
    if not ctx or not ctx.set_property or not ov or not ov.lookup_seq then return end
    local payload = concat({
        tostring(ov.lookup_seq),
        sanitize_prop_field(reason or "dismissed"),
        sanitize_prop_field(exit_key or ""),
        sanitize_prop_field(sel_text or ""),
        tostring(sel_rank ~= nil and sel_rank or -1),
    }, "\t")
    pcall(ctx.set_property, ctx, DIAG_LOOKUP_EXIT_PROPERTY, payload)
end

local function key_name_for_diag(key)
    if not key then return "" end
    if key.repr then
        local ok, r = pcall(key.repr, key)
        if ok and type(r) == "string" and r ~= "" then
            return r
        end
    end
    local code = key.keycode or 0
    if code == KEY_ESCAPE then return "Escape"
    elseif code == KEY_BACKSPACE then return "BackSpace"
    elseif code == KEY_SEMICOLON then return "semicolon"
    elseif code == KEY_SPACE then return "space"
    elseif code >= 0x21 and code <= 0x7e then return char(code)
    end
    return string.format("0x%x", code)
end

------------------------------------------------------------
-- Core State Machine & Overlay Builders
------------------------------------------------------------
local Core = {}

function Core.new_state(cfg, opts)
    local resolved = {}
    for k, v in pairs(DEFAULTS) do
        resolved[k] = v
    end
    if cfg then
        for k, v in pairs(cfg) do
            resolved[k] = v
        end
    end
    return {
        cfg = resolved,
        opts = opts or {},
        overlay = nil,
        refreshing = false,
        _dict_zh_en = nil,
        _dict_en_trans = nil,
        _dict_en_ec = nil,
        _dict_en_expand = nil,
        _dict_en_fuzzy = nil,
    }
end

function Core.build_zh_en_overlay(s, source, seg_start, seg_end, preedit, source_index)
    local cfg = s.cfg
    local zh_dict = get_dict(s, "zh_en")
    local match = zh_dict and Dicts.lookup_zh_en_best(zh_dict, source) or nil

    if not match or not match.candidates or #match.candidates == 0 then
        return {
            mode = "miss",
            source = source,
            clean_source = source,
            matched = "",
            fb = "none",
            cnt = 0,
            tot = 0,
            ph = 0,
            mn = 0,
            source_index = source_index or 0,
            start = seg_start,
            _end = seg_end,
            preedit = preedit,
            prompt = "〔英译·" .. source .. "：无匹配，Esc/退格/; 返回〕",
            items = {
                {
                    text = source,
                    comment = "(无匹配 · Esc/; 返回)",
                    type = "semicolon_miss",
                },
            },
        }
    end

    local total_raw = #match.candidates
    local max_n = min(total_raw, cfg.zh_en_max_candidates)
    local items = {}
    local any_meaning = false
    for i = 1, max_n do
        local word = match.candidates[i]
        local comment = ""
        if cfg.zh_en_comment_max_meanings > 0 then
            local entry = lookup_en_trans_with_fallback(s, word)
            if entry then
                comment = Dicts.format_en_comment(entry, cfg.zh_en_comment_max_meanings, cfg.zh_en_comment_max_cols)
                if comment ~= "" then
                    any_meaning = true
                end
            end
        end
        if comment == "" then
            comment = "(英译·" .. match.matched .. ")"
        end
        items[i] = {
            text = word,
            comment = comment,
            type = "semicolon_zh_en",
        }
    end

    local prompt
    if match.matched == source then
        prompt = "〔英译·" .. source .. "〕"
    else
        prompt = "〔英译·" .. source .. "→" .. match.matched .. "〕"
    end

    return {
        mode = "zh_en",
        source = source,
        clean_source = source,
        matched = match.matched,
        fb = match.fb or "exact",
        cnt = #items,
        tot = total_raw,
        ph = 0,
        mn = any_meaning and 1 or 0,
        source_index = source_index or 0,
        start = seg_start,
        _end = seg_end,
        preedit = preedit,
        prompt = prompt,
        items = items,
    }
end

local function build_exact_en_items(lead_space, raw_source, clean_source, expansions, completions, trans, max_cands)
    local items = {}
    local total_raw = 0
    local has_expansions = expansions and #expansions > 0
    local has_completions = completions and #completions > 0
    if has_expansions then
        total_raw = #expansions
        local max_n = min(total_raw, max_cands)
        for i = 1, max_n do
            local exp = expansions[i]
            items[i] = {
                text = lead_space .. exp.value,
                comment = "(" .. exp.label .. ")",
                type = "semicolon_en_expand",
            }
        end
    elseif has_completions then
        total_raw = #completions
        local max_n = min(total_raw, max_cands)
        for i = 1, max_n do
            local comp = completions[i]
            local cmt = (comp.hint ~= "") and ("(短语·" .. comp.hint .. ")") or "(短语)"
            items[i] = {
                text = lead_space .. comp.phrase,
                comment = cmt,
                type = "semicolon_en_expand",
            }
        end
    else
        total_raw = 1
        local full_meaning = trans and Dicts.format_en_comment(trans, 3, 48) or ""
        local cmt = (full_meaning ~= "") and ("(原词 · " .. sub(full_meaning, 2, -2) .. ")") or "(原词)"
        items[1] = {
            text = raw_source,
            comment = cmt,
            type = "semicolon_en_expand",
        }
    end
    return items, total_raw
end

function Core.build_en_expand_overlay(s, raw_source, seg_start, seg_end, preedit, source_index)
    local cfg = s.cfg
    local lead_space = raw_source:match("^(%s+)") or ""
    local clean_source = trim(raw_source)
    local max_cands = cfg.en_expand_max_candidates

    local ee_dict = get_dict(s, "en_expand")
    local expansions = ee_dict and Dicts.lookup_en_expand(ee_dict, clean_source) or nil
    local trans, trans_src = lookup_en_trans_with_fallback(s, clean_source)
    local completions = nil
    if (not expansions or #expansions == 0) and ee_dict then
        completions = Dicts.complete_en_phrase(ee_dict, clean_source, max_cands)
    end

    local phonetic = (cfg.en_phonetic_enabled and trans and trans.phonetic ~= "") and trans.phonetic or ""
    local brief_meaning = ""
    if trans and trans.meanings and #trans.meanings > 0 then
        brief_meaning = Dicts.format_meaning(trans.meanings[1])
    end

    local has_expansions = expansions and #expansions > 0
    local has_completions = completions and #completions > 0
    local has_trans_info = (phonetic ~= "") or (brief_meaning ~= "")

    -- Level 0: Exact hit (en_expand / en_trans / english_chinese.txt fallback)
    if has_expansions or has_completions or has_trans_info then
        local header_parts = { clean_source }
        if phonetic ~= "" then
            header_parts[#header_parts + 1] = "/" .. phonetic .. "/"
        end
        if brief_meaning ~= "" then
            header_parts[#header_parts + 1] = brief_meaning
        end
        local prompt = "〔" .. concat(header_parts, " ") .. "〕"
        local items, total_raw = build_exact_en_items(
            lead_space, raw_source, clean_source, expansions, completions, trans, max_cands
        )
        local fb = (trans_src == "ec_txt") and "ec_txt" or "exact"

        return {
            mode = "en_expand",
            source = raw_source,
            clean_source = clean_source,
            matched = normalize_en_phrase(clean_source),
            fb = fb,
            cnt = #items,
            tot = total_raw,
            ph = (phonetic ~= "") and 1 or 0,
            mn = (brief_meaning ~= "") and 1 or 0,
            phonetic = phonetic,
            source_index = source_index or 0,
            start = seg_start,
            _end = seg_end,
            preedit = preedit,
            prompt = prompt,
            items = items,
        }
    end

    -- Level 1: Normalization (hyphen/space/case) and generic English stem reduction (e.g. onboarding -> onboard)
    local norm_hit = try_normalize_en_variant(s, ee_dict, clean_source)
        or try_stem_en_variant(s, ee_dict, clean_source)
    if norm_hit then
        local n_trans = norm_hit.trans
        local n_ph = (cfg.en_phonetic_enabled and n_trans and n_trans.phonetic ~= "") and n_trans.phonetic or ""
        local n_gloss = brief_gloss_text(n_trans, 24)
        local header_parts = { clean_source .. "→" .. norm_hit.variant }
        if n_ph ~= "" then
            header_parts[#header_parts + 1] = "/" .. n_ph .. "/"
        end
        if n_gloss ~= "" then
            header_parts[#header_parts + 1] = n_gloss
        end
        local prompt = "〔" .. concat(header_parts, " ") .. "〕"

        local items = {}
        local seen_text = {}
        local total_raw = 0
        local function push_item(text_val, cmt_val)
            local key = lower(trim(text_val))
            if seen_text[key] then return end
            seen_text[key] = true
            total_raw = total_raw + 1
            if #items < max_cands then
                items[#items + 1] = {
                    text = text_val,
                    comment = cmt_val,
                    type = "semicolon_en_expand",
                }
            end
        end

        if norm_hit.is_stem then
            local orig_cmt = (n_gloss ~= "")
                and ("(" .. truncate_utf8_cols("词干: " .. norm_hit.variant .. " · " .. n_gloss, 30) .. ")")
                or ("(词干: " .. norm_hit.variant .. ")")
            push_item(raw_source, orig_cmt)
            local stem_cmt = (n_gloss ~= "")
                and ("(" .. truncate_utf8_cols("词干 · " .. n_gloss, 30) .. ")")
                or "(词干)"
            push_item(lead_space .. norm_hit.variant, stem_cmt)
            if norm_hit.expansions then
                for i = 1, #norm_hit.expansions do
                    local exp = norm_hit.expansions[i]
                    push_item(lead_space .. exp.value, "(" .. exp.label .. ")")
                end
            end
        else
            if norm_hit.expansions and #norm_hit.expansions > 0 then
                for i = 1, #norm_hit.expansions do
                    local exp = norm_hit.expansions[i]
                    push_item(lead_space .. exp.value, "(" .. exp.label .. ")")
                end
            elseif norm_hit.completions and #norm_hit.completions > 0 then
                for i = 1, #norm_hit.completions do
                    local comp = norm_hit.completions[i]
                    local cmt = (comp.hint ~= "") and ("(短语·" .. comp.hint .. ")") or "(短语)"
                    push_item(lead_space .. comp.phrase, cmt)
                end
            else
                local v_cmt = (n_gloss ~= "")
                    and ("(" .. truncate_utf8_cols("规范 · " .. n_gloss, 30) .. ")")
                    or "(规范词)"
                push_item(lead_space .. norm_hit.variant, v_cmt)
                push_item(raw_source, "(原词)")
            end
        end

        return {
            mode = "en_expand",
            source = raw_source,
            clean_source = clean_source,
            matched = norm_hit.variant,
            fb = "norm",
            cnt = #items,
            tot = total_raw,
            ph = (n_ph ~= "") and 1 or 0,
            mn = (n_gloss ~= "") and 1 or 0,
            phonetic = n_ph,
            source_index = source_index or 0,
            start = seg_start,
            _end = seg_end,
            preedit = preedit,
            prompt = prompt,
            items = items,
        }
    end

    -- Level 2: Generic two-word / affix decompounding (e.g. onboot -> on+boot, backport -> back+port)
    local dec = try_decompound_en(s, ee_dict, clean_source)
    if not dec then
        -- Also allow decompounding after inflectional stem reduction (e.g. worktrees -> work+tree).
        local stems = generate_en_stems(normalize_en_word(clean_source))
        if stems then
            for i = 1, #stems do
                dec = try_decompound_en(s, ee_dict, stems[i])
                if dec then break end
            end
        end
    end
    if dec then
        local r_ph = (cfg.en_phonetic_enabled and dec.r_entry and dec.r_entry.phonetic ~= "") and dec.r_entry.phonetic or ""
        local r_gloss = brief_gloss_text(dec.r_entry, 20)
        local l_gloss = brief_gloss_text(dec.l_entry, 14)
        local combined_label = dec.left .. "+" .. dec.right

        local header_parts = { clean_source, "拆:" .. combined_label }
        if r_ph ~= "" then
            header_parts[#header_parts + 1] = "/" .. r_ph .. "/"
        end
        if r_gloss ~= "" then
            header_parts[#header_parts + 1] = r_gloss
        end
        local prompt = "〔" .. concat(header_parts, " ") .. "〕"

        local items = {}
        local seen_text = {}
        local total_raw = 0
        local function push_item(text_val, cmt_val)
            local key = lower(trim(text_val))
            if seen_text[key] then return end
            seen_text[key] = true
            total_raw = total_raw + 1
            if #items < max_cands then
                items[#items + 1] = {
                    text = text_val,
                    comment = cmt_val,
                    type = "semicolon_en_expand",
                }
            end
        end

        -- Item #1: original compound word so Space/Enter commits it directly!
        local c1_body = "拆: " .. dec.left .. "+" .. dec.right
        if r_gloss ~= "" then
            c1_body = c1_body .. " · " .. r_gloss
        end
        push_item(raw_source, "(" .. truncate_utf8_cols(c1_body, 30) .. ")")

        -- Item #2: right-hand head stem with its meaning.
        local r_cmt = (r_gloss ~= "")
            and ("(" .. truncate_utf8_cols("词根 · " .. r_gloss, 30) .. ")")
            or "(词根)"
        push_item(lead_space .. dec.right, r_cmt)

        -- Right-hand stem expansions (e.g. boots / booted / booting).
        local r_exps = ee_dict and Dicts.lookup_en_expand(ee_dict, dec.right) or nil
        if r_exps then
            for i = 1, #r_exps do
                local exp = r_exps[i]
                push_item(lead_space .. exp.value, "(" .. exp.label .. ")")
            end
        end

        -- Left-hand substantive word meaning (skip pure short affixes).
        if #dec.left >= 3 and l_gloss ~= "" and dec.left ~= dec.right then
            push_item(
                lead_space .. dec.left,
                "(" .. truncate_utf8_cols("前词 · " .. l_gloss, 30) .. ")"
            )
        end

        -- Optional small fuzzy supplement (up to 3) when decompound yielded few items.
        if #items < 5 then
            local fz = find_fuzzy_en_candidates(s, clean_source, 3, seen_text)
            if fz then
                for i = 1, #fz do
                    local hit = fz[i]
                    local fg = brief_gloss_text(hit.entry, 20)
                    local fcmt = (fg ~= "")
                        and ("(" .. truncate_utf8_cols("近似 · " .. fg, 30) .. ")")
                        or "(近似)"
                    push_item(lead_space .. hit.word, fcmt)
                end
            end
        end

        local any_mn = (r_gloss ~= "" or l_gloss ~= "") and 1 or 0
        return {
            mode = "en_expand",
            source = raw_source,
            clean_source = clean_source,
            matched = combined_label,
            fb = "decompound",
            cnt = #items,
            tot = total_raw,
            ph = (r_ph ~= "") and 1 or 0,
            mn = any_mn,
            phonetic = r_ph,
            source_index = source_index or 0,
            start = seg_start,
            _end = seg_end,
            preedit = preedit,
            prompt = prompt,
            items = items,
        }
    end

    -- Level 3: Fuzzy / typo fallback (OSA <= 1-2 & strong prefix, <15ms bounded)
    local fuzzy_limit = min(7, max_cands)
    local fuzzy_hits, fuzzy_total = find_fuzzy_en_candidates(s, clean_source, fuzzy_limit)
    if fuzzy_hits and #fuzzy_hits > 0 then
        local first = fuzzy_hits[1]
        local f_ph = (cfg.en_phonetic_enabled and first.entry and first.entry.phonetic ~= "") and first.entry.phonetic or ""
        local items = {}
        local any_mn = false
        for i = 1, #fuzzy_hits do
            local hit = fuzzy_hits[i]
            local fg = brief_gloss_text(hit.entry, 22)
            if fg ~= "" then any_mn = true end
            local cmt = (fg ~= "")
                and ("(" .. truncate_utf8_cols("近似 · " .. fg, 30) .. ")")
                or "(近似)"
            items[i] = {
                text = lead_space .. hit.word,
                comment = cmt,
                type = "semicolon_en_expand",
            }
        end

        return {
            mode = "en_expand",
            source = raw_source,
            clean_source = clean_source,
            matched = first.word,
            fb = "fuzzy",
            cnt = #items,
            tot = fuzzy_total or #items,
            ph = (f_ph ~= "") and 1 or 0,
            mn = any_mn and 1 or 0,
            phonetic = f_ph,
            source_index = source_index or 0,
            start = seg_start,
            _end = seg_end,
            preedit = preedit,
            prompt = "〔" .. clean_source .. " · 近似词〕",
            items = items,
        }
    end

    -- Level 4: True miss across all dictionaries and fallbacks.
    return {
        mode = "miss",
        source = raw_source,
        clean_source = clean_source,
        matched = "",
        fb = "none",
        cnt = 0,
        tot = 0,
        ph = 0,
        mn = 0,
        source_index = source_index or 0,
        start = seg_start,
        _end = seg_end,
        preedit = preedit,
        prompt = "〔" .. clean_source .. "：无展开/释义，Esc/退格/; 返回〕",
        items = {
            {
                text = raw_source,
                comment = "(无匹配 · Esc/; 返回)",
                type = "semicolon_miss",
            },
        },
    }
end

-- Strict check for normal-mode 0-candidate pure-English input (^[A-Za-z][A-Za-z0-9'_-]*$).
local function is_zero_cand_english_input(s, min_len)
    if type(s) ~= "string" or #s < (min_len or 4) then return false end
    local b1 = byte(s, 1)
    if not ((b1 >= 65 and b1 <= 90) or (b1 >= 97 and b1 <= 122)) then
        return false
    end
    for i = 2, #s do
        local b = byte(s, i)
        if not ((b >= 65 and b <= 90) or (b >= 97 and b <= 122)
            or (b >= 48 and b <= 57) or b == 39 or b == 45 or b == 95)
        then
            return false
        end
    end
    return true
end

-- Normal-mode lightweight fallback when ALL upstream translators yield 0 candidates
-- for a pure ASCII English input (len >= 4). Prevents the candidate bar from vanishing
-- while strictly honoring #16 width budgets and preserving diagnostic vocab-gap visibility
-- via explicit candidate types (en_fallback_fuzzy / en_fallback_norm / en_fallback_decomp / en_fallback_raw).
function Core.build_normal_zero_cand_fallback(s, raw_input)
    local cfg = s.cfg
    if not cfg.enabled or not cfg.en_zero_cand_fallback then
        return nil
    end
    if not is_zero_cand_english_input(raw_input, cfg.en_zero_cand_fallback_min_len) then
        return nil
    end

    local max_n = cfg.en_zero_cand_fallback_max or 3
    if max_n <= 0 then return nil end
    local max_cols = cfg.en_comment_max_cols or 20
    local max_cmt_cands = cfg.en_comment_max_candidates or 2
    local total_max_cols = cfg.en_comment_total_max_cols or 32

    local ee_dict = get_dict(s, "en_expand")
    local items = {}
    local seen = {}
    local annotated = 0
    local total_cols = 0

    local function push(text_val, raw_cmt, cand_type)
        if #items >= max_n then return end
        local key = lower(trim(text_val))
        if key == "" or seen[key] then return end
        seen[key] = true
        local final_cmt = ""
        if raw_cmt and raw_cmt ~= ""
            and (max_cmt_cands <= 0 or annotated < max_cmt_cands)
            and (total_max_cols <= 0 or total_cols < total_max_cols)
        then
            local c = raw_cmt
            if max_cols > 0 and utf8_display_width(c) > max_cols then
                -- Keep outer parentheses tidy
                local inner = (#c >= 2 and sub(c, 1, 1) == "(" and sub(c, -1) == ")") and sub(c, 2, -2) or c
                local trunc = truncate_utf8_cols(inner, max_cols - 2)
                c = "(" .. trunc .. ")"
            end
            local cw = utf8_display_width(c)
            if total_max_cols <= 0 or annotated == 0 or (total_cols + cw <= total_max_cols) then
                final_cmt = c
                annotated = annotated + 1
                total_cols = total_cols + cw
            end
        end
        items[#items + 1] = {
            text = text_val,
            comment = final_cmt,
            type = cand_type,
        }
    end

    local function gloss_cmt(entry)
        if not entry then return "" end
        return Dicts.format_en_comment(entry, 1, max_cols)
    end

    -- 1. Exact hit in expanded disk dict (rare case: in 773k en_full but not in Rime table.bin)
    local exact_entry = lookup_en_trans_with_fallback(s, raw_input)
    if exact_entry then
        push(raw_input, gloss_cmt(exact_entry), "en_fallback_norm")
        return items
    end

    -- 2. Normalization / generic stem reduction
    local norm_hit = try_normalize_en_variant(s, ee_dict, raw_input)
        or try_stem_en_variant(s, ee_dict, raw_input)
    if norm_hit then
        if norm_hit.is_stem then
            local c1 = format_tagged_comment(norm_hit.variant, norm_hit.trans, max_cols, gloss_cmt, "(词干)")
            push(raw_input, c1, "en_fallback_norm")
            push(norm_hit.variant, gloss_cmt(norm_hit.trans), "en_fallback_norm")
        else
            push(norm_hit.variant, gloss_cmt(norm_hit.trans), "en_fallback_norm")
            push(raw_input, "(原串)", "en_fallback_raw")
        end
        return items
    end

    -- 3. Generic two-word / productive-prefix decompounding (e.g. preboot -> pre+boot)
    local dec = try_decompound_en(s, ee_dict, raw_input)
    if dec then
        local c1 = format_tagged_comment(dec.left .. "+" .. dec.right, dec.r_entry, max_cols, gloss_cmt, "(拆词)")
        -- For non-prefix word+word splits (e.g. statefull -> state+full), prefer a high-confidence
        -- 1-edit same-first-letter typo correction (stateful) at #1 so Space fixes the typo,
        -- while keeping the user's raw string cleanly at #2!
        if not dec.l_is_prefix then
            local fz = find_fuzzy_en_candidates(s, raw_input, 2, nil)
            if fz and fz[1] and fz[1].dist <= 1.0 and fz[1].same_first == 0 then
                push(fz[1].word, gloss_cmt(fz[1].entry), "en_fallback_fuzzy")
                push(raw_input, c1, "en_fallback_decomp")
                if #items < max_n then
                    push(dec.right, gloss_cmt(dec.r_entry), "en_fallback_decomp")
                end
                return items
            end
        end
        push(raw_input, c1, "en_fallback_decomp")
        push(dec.right, gloss_cmt(dec.r_entry), "en_fallback_decomp")
        if #items < max_n then
            local fz = find_fuzzy_en_candidates(s, raw_input, 1, seen)
            if fz and fz[1] and fz[1].dist <= 1.0 then
                push(fz[1].word, gloss_cmt(fz[1].entry), "en_fallback_fuzzy")
            end
        end
        return items
    end

    -- 4. Fast fuzzy typo correction (e.g. defaut -> default, obboot -> onboot/reboot/boot)
    local fz = find_fuzzy_en_candidates(s, raw_input, max_n, nil)
    if fz and #fz > 0 then
        if fz[1].dist <= 1.0 then
            -- High-confidence 1-edit typo: put correction #1 so Space fixes it, raw string #2
            push(fz[1].word, gloss_cmt(fz[1].entry), "en_fallback_fuzzy")
            push(raw_input, "(原串)", "en_fallback_raw")
            if fz[2] then
                push(fz[2].word, gloss_cmt(fz[2].entry), "en_fallback_fuzzy")
            end
        else
            -- OSA=2 fuzzy: put top 2 fuzzy candidates + raw string as #3
            push(fz[1].word, gloss_cmt(fz[1].entry), "en_fallback_fuzzy")
            if fz[2] then
                push(fz[2].word, gloss_cmt(fz[2].entry), "en_fallback_fuzzy")
            end
            push(raw_input, "(原串)", "en_fallback_raw")
        end
        return items
    end

    -- 5. Absolute floor: emit raw string candidate so candidate bar never vanishes silently
    push(raw_input, "", "en_fallback_raw")
    return items
end

function Core.annotate_english_comment(s, text, existing_comment)
    local cfg = s.cfg
    if not cfg.enabled or not cfg.en_comment_enabled then
        return nil
    end
    if type(text) ~= "string" or #text < cfg.en_comment_min_len then
        return nil
    end
    -- Only annotate when existing comment is empty or Wanxiang's placeholder "~".
    if existing_comment and existing_comment ~= "" and existing_comment ~= "~" and trim(existing_comment) ~= "" then
        return nil
    end
    -- Fast ASCII-only check: Chinese candidates reject on byte #1 with zero allocation.
    if not is_ascii_english(text, cfg.en_comment_min_len) then
        return nil
    end
    local clean = trim(text)
    if #clean < cfg.en_comment_min_len then
        return nil
    end
    local entry = lookup_en_trans_with_fallback(s, clean)
    if not entry or #entry.meanings == 0 then
        return nil
    end
    local cmt = Dicts.format_en_comment(entry, cfg.en_comment_max_meanings, cfg.en_comment_max_cols)
    if cmt == "" then return nil end
    return cmt
end

------------------------------------------------------------
-- Rime Context & Key Helpers
------------------------------------------------------------
local function key_mods(key)
    if key.ctrl and key.alt and key.super and key.shift then
        return key:ctrl() == true, key:alt() == true, key:super() == true, key:shift() == true
    end
    local mods = key.modifier or 0
    local shift = (floor(mods / 1) % 2) == 1
    local ctrl = (floor(mods / 4) % 2) == 1
    local alt = (floor(mods / 8) % 2) == 1
    local super = (floor(mods / 64) % 2) == 1
    return ctrl, alt, super, shift
end

local function is_special_context(ctx)
    if not ctx then return true end
    if ctx.get_option and ctx:get_option("ascii_mode") then
        return true
    end
    local code = ctx.input or ""
    if code == "" then return true end
    local b1 = byte(code, 1)
    -- Skip Wanxiang reverse lookup (`) and command/symbol (/) prefixes strictly.
    if b1 == 96 or b1 == 47 then
        return true
    end
    local comp = ctx.composition
    if not comp or (comp.empty and comp:empty()) then
        return false
    end
    local seg = comp.back and comp:back() or nil
    if not seg or not seg.has_tag then return false end
    for i = 1, #SPECIAL_TAGS do
        if seg:has_tag(SPECIAL_TAGS[i]) then
            return true
        end
    end
    return false
end

local function is_overlay_nav_or_select_key(code, ctrl, alt, super, shift)
    if ctrl or alt or super then
        return false
    end
    if code == KEY_TAB or code == KEY_ISO_LEFT_TAB then
        return true
    end
    if not shift then
        if code == KEY_SPACE
            or (code >= 0x30 and code <= 0x39)
            or (code >= KEY_KP_0 and code <= KEY_KP_9)
            or code == KEY_UP
            or code == KEY_DOWN
            or code == KEY_PAGE_UP
            or code == KEY_PAGE_DOWN
            or code == KEY_HOME
            or code == KEY_END
            or code == KEY_MINUS
            or code == KEY_EQUAL
        then
            return true
        end
    end
    return false
end

local function get_highlighted_candidate(ctx)
    if not ctx then return nil, nil, 0 end
    local comp = ctx.composition
    local seg = (comp and not comp:empty() and comp.back) and comp:back() or nil
    local sel_idx = (seg and tonumber(seg.selected_index)) or 0

    local cand = nil
    if ctx.get_selected_candidate then
        local ok, c = pcall(ctx.get_selected_candidate, ctx)
        if ok and c then cand = c end
    end
    if not cand and seg and seg.menu then
        local ok_empty, is_empty = pcall(seg.menu.empty, seg.menu)
        if ok_empty and not is_empty then
            pcall(seg.menu.prepare, seg.menu, sel_idx + 1)
            local ok_c, c = pcall(seg.menu.get_candidate_at, seg.menu, sel_idx)
            if ok_c and c then cand = c end
        end
    end
    return cand, seg, sel_idx
end

local function clear_overlay_prompt(ctx, overlay)
    if not ctx or not overlay then return end
    local comp = ctx.composition
    if not comp or (comp.empty and comp:empty()) then return end
    local seg = comp.back and comp:back() or nil
    if seg and seg.prompt == overlay.prompt then
        pcall(function() seg.prompt = "" end)
    end
end

local function refresh_composition_safe(s, ctx)
    if not ctx or not ctx.refresh_non_confirmed_composition then return end
    s.refreshing = true
    pcall(ctx.refresh_non_confirmed_composition, ctx)
    s.refreshing = false
end

local function restore_highlight_safe(ctx, index)
    if not ctx or not index or index <= 0 then return end
    if ctx.highlight then
        pcall(ctx.highlight, ctx, index)
    else
        local comp = ctx.composition
        local seg = (comp and not comp:empty() and comp.back) and comp:back() or nil
        if seg then
            pcall(function() seg.selected_index = index end)
        end
    end
end

function Core.exit_overlay(s, ctx, restore_cursor, exit_reason, exit_key)
    local ov = s.overlay
    if not ov then return false end
    local old_idx = ov.source_index
    s.overlay = nil
    publish_diag_lookup_exit(ctx, ov, exit_reason or "dismissed", exit_key or "", "", -1)
    clear_overlay_prompt(ctx, ov)
    refresh_composition_safe(s, ctx)
    if restore_cursor and old_idx and old_idx > 0 then
        restore_highlight_safe(ctx, old_idx)
    end
    return true
end

function Core.try_open_overlay(s, ctx)
    local cfg = s.cfg
    if not cfg.enabled or not ctx then return false end
    if not (ctx.is_composing and ctx:is_composing()) then return false end
    local full_input = ctx.input or ""
    if full_input == "" then return false end
    if is_special_context(ctx) then return false end

    local cand, seg, sel_idx = get_highlighted_candidate(ctx)
    local seg_start = (cand and cand.start) or (seg and seg.start) or 0
    local seg_end = (cand and cand._end) or (seg and seg._end) or #full_input
    local cand_type = cand and cand.type or ""
    local is_en_fallback = type(cand_type) == "string" and sub(cand_type, 1, 12) == "en_fallback_"
    -- If the highlighted candidate was synthesized by our normal-mode 0-candidate fallback,
    -- look up full_input directly so ';' shows the full overlay for what the user actually typed.
    local cand_text = is_en_fallback and full_input or (cand and cand.text or "")
    local preedit = is_en_fallback and full_input or ((cand and cand.preedit and cand.preedit ~= "") and cand.preedit or full_input)

    local trimmed = trim(cand_text)
    local overlay = nil

    if trimmed ~= "" and is_ascii_english(trimmed, 1) then
        if cfg.en_expand_enabled then
            overlay = Core.build_en_expand_overlay(s, cand_text, seg_start, seg_end, preedit, sel_idx)
        end
    elseif trimmed ~= "" and contains_han(trimmed) then
        if cfg.zh_en_enabled then
            overlay = Core.build_zh_en_overlay(s, trimmed, seg_start, seg_end, preedit, sel_idx)
        end
    elseif is_ascii_english(full_input, 1) then
        if cfg.en_expand_enabled then
            overlay = Core.build_en_expand_overlay(s, full_input, seg_start, seg_end, full_input, sel_idx)
        end
    end

    if not overlay then
        return false
    end

    lookup_serial = lookup_serial + 1
    overlay.lookup_seq = lookup_serial
    overlay.input = full_input
    overlay.last_selected_index = 0
    s.overlay = overlay
    publish_diag_lookup(ctx, overlay)
    refresh_composition_safe(s, ctx)
    return true
end

function Core.on_key(s, key, ctx)
    if not s or not s.cfg.enabled or not key or not ctx then
        return K_NOOP
    end
    if key.release and key:release() then
        return K_NOOP
    end

    local code = key.keycode or 0
    -- Ignore standalone modifier presses.
    if code >= KEY_MOD_MIN and code <= KEY_MOD_MAX then
        return K_NOOP
    end

    local ctrl, alt, super, shift = key_mods(key)
    local plain = not ctrl and not alt and not super and not shift

    -- Active overlay mode handling.
    if s.overlay then
        local composing = (ctx.is_composing and ctx:is_composing()) == true
        local full_input = ctx.input or ""
        if not composing or full_input ~= s.overlay.input then
            Core.exit_overlay(s, ctx, false, "abort", "stale")
        else
            -- Escape, BackSpace, or ';' exits overlay immediately without losing preedit input.
            if plain and (code == KEY_ESCAPE or code == KEY_BACKSPACE or code == KEY_SEMICOLON) then
                Core.exit_overlay(s, ctx, true, "dismissed", key_name_for_diag(key))
                return K_ACCEPTED
            end
            -- Selection and navigation operate natively on the overlay candidate list.
            if is_overlay_nav_or_select_key(code, ctrl, alt, super, shift) then
                -- Track latest highlighted index in case of partial-segment selection.
                local _, _, hi = get_highlighted_candidate(ctx)
                s.overlay.last_selected_index = hi or 0
                return K_NOOP
            end
            -- Any other key restores the underlying candidate page first, then processes normally.
            Core.exit_overlay(s, ctx, false, "dismissed", key_name_for_diag(key))
            return K_NOOP
        end
    end

    -- Trigger on plain ';' while composing. Empty/non-composing ';' always passes through!
    if plain and code == KEY_SEMICOLON then
        if Core.try_open_overlay(s, ctx) then
            return K_ACCEPTED
        end
    end

    return K_NOOP
end

function Core.on_update(s, ctx)
    if not s or s.refreshing or not s.overlay or not ctx then
        return
    end
    local composing = (ctx.is_composing and ctx:is_composing()) == true
    local full_input = ctx.input or ""
    if not composing or full_input ~= s.overlay.input then
        local ov = s.overlay
        s.overlay = nil
        publish_diag_lookup_exit(ctx, ov, "abort", "clear", "", -1)
        clear_overlay_prompt(ctx, ov)
        return
    end
    -- Partial segment selection confirmed our segment and advanced seg.start: exit overlay cleanly.
    local comp = ctx.composition
    local seg = (comp and not comp:empty() and comp.back) and comp:back() or nil
    if seg and seg.start ~= s.overlay.start then
        local ov = s.overlay
        s.overlay = nil
        local idx = ov.last_selected_index or 0
        local item = ov.items and ov.items[idx + 1] or nil
        publish_diag_lookup_exit(ctx, ov, "selected", "", item and item.text or "", idx)
        clear_overlay_prompt(ctx, ov)
    end
end

function Core.on_commit(s)
    if s then
        s.overlay = nil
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
        s = Core.new_state(load_config(config))
        s.id = id
        sessions[id] = s
    else
        s.cfg = load_config(config)
    end
    env.state = s
    return s
end

------------------------------------------------------------
-- Rime Processor (P)
------------------------------------------------------------
local P = {}

function P.init(env)
    pcall(function()
        local s = attach_or_create_state(env)
        local ctx = env.engine and env.engine.context
        if ctx and ctx.commit_notifier then
            env._commit_conn = ctx.commit_notifier:connect(function()
                pcall(Core.on_commit, s)
            end)
        end
        if ctx and ctx.update_notifier then
            env._update_conn = ctx.update_notifier:connect(function(c)
                pcall(Core.on_update, s, c)
            end)
        end
    end)
end

function P.func(key, env)
    local s = env and env.state
    local ctx = env and env.engine and env.engine.context
    if not s or not ctx then return K_NOOP end
    local ok, res = pcall(Core.on_key, s, key, ctx)
    if ok and res ~= nil then
        return res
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
        if s and sessions[s.id] == s then
            sessions[s.id] = nil
        end
        env.state = nil
    end)
end

------------------------------------------------------------
-- Rime Filter (F)
------------------------------------------------------------
local F = {}

function F.init(env)
    pcall(attach_or_create_state, env)
end

function F.func(input, env)
    local s = env and env.state
    local ctx = env and env.engine and env.engine.context
    if not s or not s.cfg.enabled then
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    -- 1. Active ';' overlay mode: replace candidate list directly with overlay items.
    local ov = s.overlay
    if ov and ctx and (ctx.input or "") == ov.input then
        local comp = ctx.composition
        local seg = (comp and not comp:empty() and comp.back) and comp:back() or nil
        if not seg or seg.start == ov.start then
            if seg and ov.prompt then
                pcall(function() seg.prompt = ov.prompt end)
            end
            local items = ov.items
            local n = #items
            for i = 1, n do
                local item = items[i]
                local cand = Candidate(item.type, ov.start, ov._end, item.text, item.comment or "")
                cand.preedit = ov.preedit or ov.input
                cand.quality = 1000 - i
                yield(cand)
            end
            return
        end
    end

    -- 2. Normal mode: non-intrusive concise Chinese comment on regular English candidates,
    --    plus lightweight pure-English fallback when upstream yields 0 candidates.
    if is_special_context(ctx) then
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    local do_comment = s.cfg.en_comment_enabled == true
    local annotated = 0
    local total_comment_cols = 0
    local max_cands = s.cfg.en_comment_max_candidates or 0
    local total_max_cols = s.cfg.en_comment_total_max_cols or 0
    local yielded = 0

    for cand in input:iter() do
        yielded = yielded + 1
        local out_cand = cand
        if do_comment
            and (max_cands <= 0 or annotated < max_cands)
            and (total_max_cols <= 0 or total_comment_cols < total_max_cols)
        then
            local ok, cmt = pcall(Core.annotate_english_comment, s, cand.text, cand.comment)
            if ok and cmt and cmt ~= "" then
                local cmt_cols = utf8_display_width(cmt)
                if total_max_cols <= 0 or annotated == 0 or (total_comment_cols + cmt_cols <= total_max_cols) then
                    pcall(function() cand.comment = cmt end)
                    if cand.comment ~= cmt and ShadowCandidate then
                        local ok_sh, sc = pcall(ShadowCandidate, cand, cand.type, cand.text, cmt, true)
                        if ok_sh and sc then
                            out_cand = sc
                        end
                    end
                    annotated = annotated + 1
                    total_comment_cols = total_comment_cols + cmt_cols
                end
            end
        end
        yield(out_cand)
    end

    -- Zero-candidate pure-English fallback (never runs when ANY Chinese or English candidate exists!)
    if yielded == 0 and s.cfg.en_zero_cand_fallback and ctx then
        local raw_input = ctx.input or ""
        local ok_fb, fb_items = pcall(Core.build_normal_zero_cand_fallback, s, raw_input)
        if ok_fb and fb_items and #fb_items > 0 then
            local comp = ctx.composition
            local seg = (comp and not comp:empty() and comp.back) and comp:back() or nil
            local seg_start = (seg and seg.start) or 0
            local seg_end = (seg and seg._end) or #raw_input
            for i = 1, #fb_items do
                local item = fb_items[i]
                local cand = Candidate(item.type, seg_start, seg_end, item.text, item.comment or "")
                cand.preedit = raw_input
                cand.quality = 100 - i
                yield(cand)
            end
        end
    end
end

function F.fini(env)
    env.state = nil
end

return {
    P = P,
    F = F,
    _core = Core,
    _dicts = Dicts,
    _bsd = BinarySearchDict,
    _defaults = DEFAULTS,
    _helpers = {
        trim = trim,
        normalize_en_word = normalize_en_word,
        normalize_en_phrase = normalize_en_phrase,
        is_ascii_english = is_ascii_english,
        is_pure_ascii_alpha = is_pure_ascii_alpha,
        osa_bounded = osa_bounded,
        generate_en_stems = generate_en_stems,
        contains_han = contains_han,
        utf8_offsets = utf8_offsets,
        utf8_display_width = utf8_display_width,
        truncate_utf8_cols = truncate_utf8_cols,
        byte_cmp = byte_cmp,
        is_obscure_entry = is_obscure_entry,
        format_tagged_comment = format_tagged_comment,
    },
}
