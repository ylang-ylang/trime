-- session_context_reranker.lua
-- Pure local, pure general, zero-hardcoded-wordlist stateful session context reranker
-- for Rime (Linux fcitx5-rime + Android Trime, LuaJIT 2.1 & Lua 5.3/5.4/5.5 compatible).
--
-- Mounting in wanxiang.custom.yaml:
--   engine/processors/@before 1: lua_processor@*session_context_reranker*P
--   engine/filters/@before 13: lua_filter@*session_context_reranker*F

local byte = string.byte
local sub = string.sub
local exp = math.exp
local floor = math.floor
local max = math.max
local log_fn = math.log

local LN2 = log_fn(2)
local BACKSPACE_KEYCODE = 0xff08
local ESCAPE_KEYCODE = 0xff1b
local K_NOOP = 2

local SESSION_PROPERTY = "session_context_reranker.session_id"
local RERANK_META_PROPERTY = "session_context_reranker.last_rerank"
local sessions = setmetatable({}, { __mode = "v" })
local session_serial = 0

local BLOCKED_TYPES = {
    custom_phrase = true,
    abbrev = true,
    punct = true,
    table = true,
    user_table = true,
    completion = true,
    predict = true,
    raw = true,
    reverse_lookup = true,
    super_symbol = true,
}

local ELIGIBLE_TYPES = {
    phrase = true,
    user_phrase = true,
    sentence = true,
    simplified = true,
}

local SPECIAL_TAGS = {
    "number",
    "unicode",
    "punct",
    "calculator",
    "shijian",
    "super_symbol",
    "super_sym",
    "super_emoji",
    "super_sym_pre",
    "super_emoji_pre",
    "wanxiang_reverse",
    "wanxiang_predict",
    "prediction",
    "email",
    "url",
}

local DEFAULTS = {
    enabled = true,
    history_size = 40,
    morpheme_window = 10,
    half_life_sec = 300.0,
    max_age_sec = 900.0,
    undo_window_sec = 3.0,
    undo_burst_sec = 1.5,
    undo_chain_window_sec = 6.0,
    max_undo_items = 16,
    userdb_undo_enabled = true,
    userdb_undo_max_prev_commits = 1,
    userdb_max_word_len = 7,
    suppress_sec = 120.0,
    transition_gap_sec = 30.0,
    window_size = 8,
    min_term_len = 2,
    max_term_len = 6,
    exact_weight = 2.0,
    morph_weight = 0.90,
    max_morph_score = 0.90,
    bigram_weight = 0.25,
    single_char_factor = 0.50,
    trans_weight = 0.95,
    rank_penalty = 0.04,
    rank1_threshold = 1.45,
    rank1_min_clean_count = 2,
    rank2_threshold = 0.45,
    top1_margin = 0.35,
    active_top1_floor = 0.45,
    active_top1_margin = 0.45,
    rank2_margin = 0.20,
    debug_comment = false,
}

------------------------------------------------------------
-- UTF-8 & CJK helpers (pure Lua, LuaJIT + Lua 5.4/5.5 safe)
------------------------------------------------------------
local function is_han_codepoint(cp)
    return (cp >= 0x4E00 and cp <= 0x9FFF)
        or (cp >= 0x3400 and cp <= 0x4DBF)
        or (cp >= 0x20000 and cp <= 0x2A6DF)
        or (cp >= 0x2A700 and cp <= 0x2EE5F)
        or (cp >= 0x30000 and cp <= 0x323AF)
        or (cp >= 0xF900 and cp <= 0xFAFF)
        or (cp >= 0x2F800 and cp <= 0x2FA1F)
end

-- Decodes pure Han string into array of single-char UTF-8 substrings.
-- Returns nil if empty, malformed UTF-8, or contains any non-Han codepoint.
local function split_pure_han(text, max_len)
    if type(text) ~= "string" or text == "" then
        return nil, 0
    end
    local nbytes = #text
    -- Fast reject: ASCII bytes cannot be Han, and every Han char is 3 or 4 UTF-8 bytes.
    if nbytes < 3 then
        return nil, 0
    end
    local chars = {}
    local count = 0
    local i = 1
    while i <= nbytes do
        local b1 = byte(text, i)
        if b1 < 0xE0 then
            return nil, 0
        elseif b1 <= 0xEF then
            if i + 2 > nbytes then return nil, 0 end
            local b2 = byte(text, i + 1)
            local b3 = byte(text, i + 2)
            if b2 < 0x80 or b2 > 0xBF or b3 < 0x80 or b3 > 0xBF then
                return nil, 0
            end
            local cp = (b1 - 0xE0) * 4096 + (b2 - 0x80) * 64 + (b3 - 0x80)
            if not is_han_codepoint(cp) then
                return nil, 0
            end
            count = count + 1
            if max_len and count > max_len then
                return nil, count
            end
            chars[count] = sub(text, i, i + 2)
            i = i + 3
        elseif b1 <= 0xF4 then
            if i + 3 > nbytes then return nil, 0 end
            local b2 = byte(text, i + 1)
            local b3 = byte(text, i + 2)
            local b4 = byte(text, i + 3)
            if b2 < 0x80 or b2 > 0xBF or b3 < 0x80 or b3 > 0xBF or b4 < 0x80 or b4 > 0xBF then
                return nil, 0
            end
            local cp = (b1 - 0xF0) * 262144 + (b2 - 0x80) * 4096 + (b3 - 0x80) * 64 + (b4 - 0x80)
            if not is_han_codepoint(cp) then
                return nil, 0
            end
            count = count + 1
            if max_len and count > max_len then
                return nil, count
            end
            chars[count] = sub(text, i, i + 3)
            i = i + 4
        else
            return nil, 0
        end
    end
    return chars, count
end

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
-- Config & Clock helpers
------------------------------------------------------------
local function default_clock_sec()
    if rime_api and rime_api.get_time_ms then
        return rime_api.get_time_ms() / 1000.0
    end
    return os.time() * 1.0
end

local function read_bool(config, path, fallback)
    if not config or not config.get_bool then return fallback end
    local v = config:get_bool(path)
    if v == nil then return fallback end
    return v
end

local function read_number(config, path, fallback, lo, hi)
    if not config then return fallback end
    local v = nil
    if config.get_double then
        v = config:get_double(path)
    end
    if v == nil and config.get_int then
        v = config:get_int(path)
    end
    if v == nil then return fallback end
    if lo and v < lo then v = lo end
    if hi and v > hi then v = hi end
    return v
end

local function read_int(config, path, fallback, lo, hi)
    local v = read_number(config, path, fallback, lo, hi)
    return floor(v + 0.5)
end

local function load_config(config)
    local cfg = {}
    for k, v in pairs(DEFAULTS) do
        cfg[k] = v
    end
    if not config then return cfg end

    cfg.enabled = read_bool(config, "session_context/enabled", DEFAULTS.enabled)
    cfg.history_size = read_int(config, "session_context/history_size", DEFAULTS.history_size, 5, 200)
    cfg.morpheme_window = read_int(config, "session_context/morpheme_window", DEFAULTS.morpheme_window, 1, cfg.history_size)
    cfg.half_life_sec = read_number(config, "session_context/half_life_sec", DEFAULTS.half_life_sec, 10.0, 86400.0)
    cfg.max_age_sec = read_number(config, "session_context/max_age_sec", DEFAULTS.max_age_sec, cfg.half_life_sec, 86400.0)
    cfg.undo_window_sec = read_number(config, "session_context/undo_window_sec", DEFAULTS.undo_window_sec, 0.0, 30.0)
    cfg.undo_burst_sec = read_number(config, "session_context/undo_burst_sec", DEFAULTS.undo_burst_sec, 0.2, 10.0)
    cfg.undo_chain_window_sec = read_number(
        config,
        "session_context/undo_chain_window_sec",
        DEFAULTS.undo_chain_window_sec,
        cfg.undo_window_sec,
        30.0
    )
    cfg.userdb_undo_enabled = read_bool(
        config,
        "session_context/userdb_undo_enabled",
        DEFAULTS.userdb_undo_enabled
    )
    cfg.userdb_undo_max_prev_commits = read_int(
        config,
        "session_context/userdb_undo_max_prev_commits",
        DEFAULTS.userdb_undo_max_prev_commits,
        0,
        5
    )
    cfg.userdb_max_word_len = read_int(
        config,
        "translator/max_word_length",
        DEFAULTS.userdb_max_word_len,
        2,
        16
    )
    cfg.suppress_sec = read_number(config, "session_context/suppress_sec", DEFAULTS.suppress_sec, 0.0, 3600.0)
    cfg.transition_gap_sec = read_number(config, "session_context/transition_gap_sec", DEFAULTS.transition_gap_sec, 1.0, 300.0)
    cfg.window_size = read_int(config, "session_context/window_size", DEFAULTS.window_size, 2, 20)
    cfg.min_term_len = read_int(config, "session_context/min_term_len", DEFAULTS.min_term_len, 2, 4)
    cfg.max_term_len = read_int(config, "session_context/max_term_len", DEFAULTS.max_term_len, cfg.min_term_len, 8)
    cfg.rank1_threshold = read_number(config, "session_context/rank1_threshold", DEFAULTS.rank1_threshold, 0.2, 5.0)
    cfg.rank1_min_clean_count = read_int(config, "session_context/rank1_min_clean_count", DEFAULTS.rank1_min_clean_count, 1, 10)
    cfg.rank2_threshold = read_number(config, "session_context/rank2_threshold", DEFAULTS.rank2_threshold, 0.1, cfg.rank1_threshold)
    cfg.debug_comment = read_bool(config, "session_context/debug_comment", DEFAULTS.debug_comment)
    return cfg
end

------------------------------------------------------------
-- Core Stateful Session Context Engine
------------------------------------------------------------
local Core = {}

function Core.new_state(cfg, clock_fn, userdb_undo_fn)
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
        clock = clock_fn or default_clock_sec,
        userdb_undo_fn = userdb_undo_fn,
        -- Ring buffer: slots 1..history_size, head = most recently written slot (0 when empty)
        ring = {},
        head = 0,
        size = 0,
        active_count = 0,
        commit_seq = 0,
        last_word = nil,
        last_word_time = nil,
        -- Multi-commit recent undo tail (oldest -> newest) for accurate burst BackSpace alignment
        undo_tail = {},
        undo_bs_count = 0,
        undo_last_bs_time = nil,
        undo_burst_anchor_time = nil,
        -- Dynamic wrong-word negative cooldown (word -> suppression record)
        suppressed = {},
    }
end

local function decay_weight(dt, half_life, max_age)
    if dt < 0 then dt = 0 end
    if dt > max_age then return 0.0 end
    return exp(-LN2 * dt / half_life)
end

-- Iterates ring buffer entries from newest to oldest.
local function iter_ring_newest(s, fn)
    local size = s.size
    if size == 0 then return end
    local cap = s.cfg.history_size
    local idx = s.head
    for _ = 1, size do
        local entry = s.ring[idx]
        if entry then
            if fn(entry, idx) == false then
                return
            end
        end
        idx = idx - 1
        if idx < 1 then idx = cap end
    end
end

local function push_entry(s, entry)
    local cap = s.cfg.history_size
    local next_idx = s.head + 1
    if next_idx > cap then next_idx = 1 end
    local evicted = s.ring[next_idx]
    if evicted and evicted.active then
        s.active_count = max(0, s.active_count - 1)
    end
    s.ring[next_idx] = entry
    s.head = next_idx
    if s.size < cap then
        s.size = s.size + 1
    end
    if entry.active then
        s.active_count = s.active_count + 1
    end
    return next_idx
end

-- Checks whether `word` is currently under dynamic wrong-word suppression.
-- Lifts suppression automatically once the cooldown expires OR once the user
-- cleanly commits `word` again and leaves it un-backspaced for >= undo_window_sec.
function Core.is_suppressed(s, word, now_override)
    if not s or not word then return false end
    local rec = s.suppressed[word]
    if not rec then return false end
    local now = now_override or s.clock()
    if now >= rec.until_time then
        s.suppressed[word] = nil
        return false
    end
    if rec.recovery_entry and rec.recovery_entry.active and rec.recovery_time then
        if (now - rec.recovery_time) >= s.cfg.undo_window_sec then
            s.suppressed[word] = nil
            return false
        end
    end
    return true
end

local function prune_suppressed(s, now)
    for w, rec in pairs(s.suppressed) do
        if now >= rec.until_time then
            s.suppressed[w] = nil
        elseif rec.recovery_entry and rec.recovery_entry.active and rec.recovery_time
            and (now - rec.recovery_time) >= s.cfg.undo_window_sec
        then
            s.suppressed[w] = nil
        end
    end
end

-- Invalidates ALL active history entries for `word` and registers dynamic cooldown suppression.
local function suppress_word(s, word, now)
    if not word or word == "" then return end
    iter_ring_newest(s, function(entry)
        if entry.active and entry.text == word then
            entry.active = false
            s.active_count = max(0, s.active_count - 1)
        end
    end)
    if s.cfg.suppress_sec and s.cfg.suppress_sec > 0 then
        s.suppressed[word] = {
            until_time = now + s.cfg.suppress_sec,
            since = now,
            recovery_entry = nil,
            recovery_time = nil,
        }
    end
    prune_suppressed(s, now)
end

local function refresh_last_word(s, now)
    local found_word, found_time = nil, nil
    iter_ring_newest(s, function(entry)
        if entry.active and not Core.is_suppressed(s, entry.text, now) then
            if now - entry.time <= s.cfg.transition_gap_sec then
                found_word = entry.text
                found_time = entry.time
            end
            return false
        end
    end)
    s.last_word = found_word
    s.last_word_time = found_time
end

local function trim_undo_tail_right(s, chars_to_trim)
    local tail = s.undo_tail
    while chars_to_trim > 0 and #tail > 0 do
        local top = tail[#tail]
        if chars_to_trim >= top.char_len then
            chars_to_trim = chars_to_trim - top.char_len
            tail[#tail] = nil
        else
            top.char_len = top.char_len - chars_to_trim
            top.entry = nil
            top.userdb_targets = nil
            top.undone = true
            chars_to_trim = 0
        end
    end
end

local function prune_undo_tail_left(s, now)
    local tail = s.undo_tail
    local n = #tail
    if n == 0 then return end
    local max_age = s.cfg.undo_chain_window_sec
    local max_items = s.cfg.max_undo_items
    local drop = 0
    for i = 1, n do
        if (now - tail[i].commit_time) > max_age or (n - i + 1) > max_items then
            drop = i
        else
            break
        end
    end
    if drop > 0 then
        local dst = 1
        for i = drop + 1, n do
            tail[dst] = tail[i]
            dst = dst + 1
        end
        for i = dst, n do
            tail[i] = nil
        end
    end
end

function Core.clear_undo(s)
    if not s then return end
    s.undo_tail = {}
    s.undo_bs_count = 0
    s.undo_last_bs_time = nil
    s.undo_burst_anchor_time = nil
end

local function append_unique_userdb_targets(dst, src)
    if not src or #src == 0 then return dst end
    dst = dst or {}
    for i = 1, #src do
        local cand = src[i]
        if cand and cand.text and cand.text ~= "" and cand.code and cand.code ~= "" then
            local dup = false
            for j = 1, #dst do
                if dst[j].text == cand.text and dst[j].code == cand.code then
                    dup = true
                    break
                end
            end
            if not dup then
                dst[#dst + 1] = cand
            end
        end
    end
    return (#dst > 0) and dst or nil
end

-- Records one commit event consisting of an ordered list of committed segments/words.
-- Optional `userdb_info` = { per_word = { [idx] = { {text, code, prev_c}, ... } }, full = { {text, code, prev_c}, ... } }
function Core.record_commit(s, words, now_override, userdb_info)
    if not s or not s.cfg.enabled then return 0 end
    if type(words) == "string" then
        words = { words }
    end
    if not words or #words == 0 then return 0 end

    local now = now_override or s.clock()
    local cfg = s.cfg
    s.commit_seq = s.commit_seq + 1
    local seq = s.commit_seq

    -- Reconcile any in-flight partial backspace burst with exact character alignment before appending.
    if s.undo_bs_count > 0 then
        trim_undo_tail_right(s, s.undo_bs_count)
        s.undo_bs_count = 0
        s.undo_last_bs_time = nil
        s.undo_burst_anchor_time = nil
    end
    prune_undo_tail_left(s, now)

    local added = 0
    local tail = s.undo_tail
    local per_word_targets = userdb_info and userdb_info.per_word or nil
    local last_pushed_item = nil

    for i = 1, #words do
        local w = words[i]
        if type(w) == "string" and w ~= "" then
            local chars, len = split_pure_han(w, cfg.max_term_len)
            local wt = per_word_targets and per_word_targets[i] or nil
            if chars and len >= cfg.min_term_len and len <= cfg.max_term_len then
                local prev = nil
                if s.last_word and s.last_word_time and (now - s.last_word_time) <= cfg.transition_gap_sec then
                    prev = s.last_word
                end
                local uniq_chars = {}
                for j = 1, len do
                    uniq_chars[chars[j]] = true
                end
                local bigrams = nil
                if len >= 2 then
                    bigrams = {}
                    for j = 1, len - 1 do
                        bigrams[chars[j] .. chars[j + 1]] = true
                    end
                end
                local entry = {
                    text = w,
                    chars = chars,
                    uniq_chars = uniq_chars,
                    bigrams = bigrams,
                    len = len,
                    time = now,
                    commit_seq = seq,
                    prev_word = prev,
                    active = true,
                }
                push_entry(s, entry)
                local item = {
                    entry = entry,
                    char_len = len,
                    commit_time = now,
                    commit_seq = seq,
                    undone = false,
                    userdb_targets = append_unique_userdb_targets(nil, wt),
                }
                tail[#tail + 1] = item
                last_pushed_item = item

                -- If word is currently suppressed, do NOT lift suppression immediately;
                -- record this commit as a recovery candidate that only lifts after >= undo_window_sec clean.
                local sup = s.suppressed[w]
                if sup then
                    if now >= sup.until_time then
                        s.suppressed[w] = nil
                        s.last_word = w
                        s.last_word_time = now
                    else
                        sup.recovery_entry = entry
                        sup.recovery_time = now
                        s.last_word = nil
                        s.last_word_time = nil
                    end
                else
                    s.last_word = w
                    s.last_word_time = now
                end

                added = added + 1
            else
                -- Non-Han, punctuation, English, single-char, or over-length segment:
                -- break immediate transition continuity cleanly; still track char length for backspace undo alignment.
                s.last_word = nil
                s.last_word_time = nil
                local clen = utf8_char_count(w)
                if clen > 0 then
                    local item = {
                        entry = nil,
                        char_len = clen,
                        commit_time = now,
                        commit_seq = seq,
                        undone = false,
                        userdb_targets = append_unique_userdb_targets(nil, wt),
                    }
                    tail[#tail + 1] = item
                    last_pushed_item = item
                end
            end
        end
    end

    if last_pushed_item and userdb_info and userdb_info.full then
        last_pushed_item.userdb_targets = append_unique_userdb_targets(
            last_pushed_item.userdb_targets,
            userdb_info.full
        )
    end

    prune_undo_tail_left(s, now)
    return added
end

-- Called when empty-preedit BackSpace is pressed.
-- Walks the multi-commit undo tail from right (newest) to left (older within undo_chain_window_sec):
-- deleting a 2-char wrong word removes ONLY that word without touching prior valid words,
-- while a 5-BackSpace burst across two rapid commits (e.g. 3-char wrong word + 2-char next word)
-- cleanly undoes and suppresses both erased words.
function Core.on_empty_backspace(s, now_override)
    if not s or not s.cfg.enabled then return false end
    local tail = s.undo_tail
    local n = #tail
    if n == 0 then return false end

    local now = now_override or s.clock()
    local cfg = s.cfg

    if s.undo_bs_count == 0 then
        local newest = tail[n]
        if (now - newest.commit_time) > cfg.undo_window_sec then
            Core.clear_undo(s)
            return false
        end
        s.undo_burst_anchor_time = now
    else
        if not s.undo_last_bs_time or (now - s.undo_last_bs_time) > cfg.undo_burst_sec then
            Core.clear_undo(s)
            return false
        end
    end

    s.undo_bs_count = s.undo_bs_count + 1
    s.undo_last_bs_time = now

    local target_offset = s.undo_bs_count
    local anchor = s.undo_burst_anchor_time or now
    local cum = 0
    local reachable_cum = 0
    local invalidated_any = false

    for i = n, 1, -1 do
        local item = tail[i]
        if (anchor - item.commit_time) > cfg.undo_chain_window_sec then
            break
        end
        local item_start = cum + 1
        cum = cum + item.char_len
        reachable_cum = cum
        if target_offset >= item_start and not item.undone and (item.entry or item.userdb_targets) then
            item.undone = true
            if item.entry then
                suppress_word(s, item.entry.text, now)
            end
            if item.userdb_targets then
                local max_prev = cfg.userdb_undo_max_prev_commits
                local can_undo_db = cfg.userdb_undo_enabled and type(s.userdb_undo_fn) == "function"
                for j = 1, #item.userdb_targets do
                    local ut = item.userdb_targets[j]
                    if ut and ut.text and ut.text ~= "" then
                        suppress_word(s, ut.text, now)
                        if can_undo_db and ut.code and ut.code ~= ""
                            and ut.prev_c ~= nil and ut.prev_c <= max_prev
                        then
                            pcall(s.userdb_undo_fn, ut.text, ut.code, ut.prev_c)
                        end
                    end
                end
            end
            invalidated_any = true
        end
    end

    if invalidated_any then
        refresh_last_word(s, now)
    end

    -- Once all reachable characters in the undo tail have been backspaced past, close undo tail
    -- so further BackSpaces cannot spill into older valid history.
    if target_offset >= reachable_cum then
        Core.clear_undo(s)
    end

    return invalidated_any
end

-- Builds decayed session context snapshot at time `now`.
-- Returns nil if no active non-expired entries exist.
function Core.build_snapshot(s, now_override)
    if not s or s.active_count <= 0 then return nil end
    local now = now_override or s.clock()
    local cfg = s.cfg
    local half_life = cfg.half_life_sec
    local max_age = cfg.max_age_sec
    local morph_limit = cfg.morpheme_window
    local settle_sec = cfg.undo_window_sec

    prune_suppressed(s, now)

    local exact_w = {}
    local exact_clean_count = {}
    local trans_w = {}
    local char_w = {}
    local bigram_w = {}
    local morph_entries = {}
    local active_seen = 0
    local morph_seen = 0

    local active_prev = nil
    if s.last_word and s.last_word_time
        and (now - s.last_word_time) <= cfg.transition_gap_sec
        and not Core.is_suppressed(s, s.last_word, now)
    then
        active_prev = s.last_word
    end

    iter_ring_newest(s, function(entry)
        if not entry.active then return end
        local dt = now - entry.time
        if dt > max_age then
            -- Ring is strictly newest-to-oldest; older entries are also expired.
            return false
        end
        local t = entry.text
        if Core.is_suppressed(s, t, now) then
            return
        end
        local w = decay_weight(dt, half_life, max_age)
        if w <= 0 then return end

        active_seen = active_seen + 1
        exact_w[t] = (exact_w[t] or 0.0) + w
        if dt >= settle_sec then
            exact_clean_count[t] = (exact_clean_count[t] or 0) + 1
        end

        if active_prev and entry.prev_word == active_prev then
            trans_w[t] = (trans_w[t] or 0.0) + w
        end

        if morph_seen < morph_limit then
            morph_seen = morph_seen + 1
            morph_entries[morph_seen] = { entry = entry, weight = w }
            for ch in pairs(entry.uniq_chars) do
                char_w[ch] = (char_w[ch] or 0.0) + w
            end
            if entry.bigrams then
                for bg in pairs(entry.bigrams) do
                    bigram_w[bg] = (bigram_w[bg] or 0.0) + w
                end
            end
        end
    end)

    if active_seen == 0 then
        return nil
    end

    return {
        exact_w = exact_w,
        exact_clean_count = exact_clean_count,
        trans_w = trans_w,
        char_w = char_w,
        bigram_w = bigram_w,
        morph_entries = morph_entries,
        active_seen = active_seen,
    }
end

-- Scores a pure-Han candidate (len 2..6) against the decayed snapshot.
-- Returns total, s_exact, s_morph, s_trans.
function Core.score_candidate(s, snap, text, chars, len)
    if not snap then return 0.0, 0.0, 0.0, 0.0 end
    local cfg = s.cfg

    -- 1) Exact Term Recency
    local s_exact = 0.0
    local r_exact = snap.exact_w[text]
    if r_exact and r_exact > 0 then
        s_exact = cfg.exact_weight * (1.0 - exp(-1.15 * r_exact))
    end

    -- 2) Shared Morpheme / Character & Bigram Overlap
    -- Exclude contributions coming solely from exact-same-word entries so Signal 1 and Signal 2 stay orthogonal.
    local exact_morph_subtract = 0.0
    if r_exact and r_exact > 0 then
        for i = 1, #snap.morph_entries do
            local me = snap.morph_entries[i]
            if me.entry.text == text then
                exact_morph_subtract = exact_morph_subtract + me.weight
            end
        end
    end

    local uniq_seen = {}
    local uniq_count = 0
    local matched_chars = 0
    local char_sum = 0.0
    for i = 1, len do
        local ch = chars[i]
        if not uniq_seen[ch] then
            uniq_seen[ch] = true
            uniq_count = uniq_count + 1
            local cw = (snap.char_w[ch] or 0.0) - exact_morph_subtract
            if cw > 1e-6 then
                matched_chars = matched_chars + 1
                char_sum = char_sum + (1.0 - exp(-1.2 * cw))
            end
        end
    end

    local bigram_bonus = 0.0
    local matched_bigrams = 0
    if len >= 2 then
        local bg_seen = {}
        for i = 1, len - 1 do
            local bg = chars[i] .. chars[i + 1]
            if not bg_seen[bg] then
                bg_seen[bg] = true
                local bw = (snap.bigram_w[bg] or 0.0) - exact_morph_subtract
                if bw > 1e-6 then
                    matched_bigrams = matched_bigrams + 1
                    bigram_bonus = bigram_bonus + cfg.bigram_weight * (1.0 - exp(-1.2 * bw))
                end
            end
        end
    end

    local s_morph = 0.0
    if matched_chars > 0 and uniq_count > 0 then
        local coverage = char_sum / uniq_count
        if matched_chars == 1 and matched_bigrams == 0 then
            coverage = coverage * cfg.single_char_factor
        end
        s_morph = cfg.morph_weight * coverage + bigram_bonus
        if s_morph > cfg.max_morph_score then
            s_morph = cfg.max_morph_score
        end
    end

    -- 3) Immediate Context Transition
    local s_trans = 0.0
    local r_trans = snap.trans_w[text]
    if r_trans and r_trans > 0 then
        s_trans = cfg.trans_weight * (1.0 - exp(-1.2 * r_trans))
    end

    return s_exact + s_morph + s_trans, s_exact, s_morph, s_trans
end

local function candidate_type_eligible(cand)
    if not cand then return false end
    local ctype = cand.type or ""
    if BLOCKED_TYPES[ctype] then return false end
    if ELIGIBLE_TYPES[ctype] then return true end
    if cand.get_genuine then
        local g = cand:get_genuine()
        if g then
            local gtype = g.type or ""
            if BLOCKED_TYPES[gtype] then return false end
            if ELIGIBLE_TYPES[gtype] then return true end
        end
    end
    return false
end

local function is_protected_pin(cand)
    if not cand then return false end
    local t = cand.type or ""
    return t == "custom_phrase" or t == "abbrev"
end

-- Reranks `window` (array of up to window_size candidates) in place.
-- Returns action ("rank1" | "rank2" | nil), promoted_cand, score_info.
function Core.rerank_window(s, window, now_override)
    local n = #window
    if n < 2 then return nil, nil, nil end

    local cfg = s.cfg
    local top1 = window[1]
    if not top1 then return nil, nil, nil end

    local top1_start = top1.start
    local top1_end = top1._end
    local top1_chars, top1_len = split_pure_han(top1.text, cfg.max_term_len)
    local top1_eligible = candidate_type_eligible(top1)
        and top1_chars ~= nil
        and top1_len >= cfg.min_term_len
        and top1_len <= cfg.max_term_len

    -- If Rank-1 is a single Chinese character, English, symbol, or over-length sentence
    -- (and not a custom_phrase), do not disturb normal non-word / single-char / long-sentence decoding.
    local top1_locked = is_protected_pin(top1)
    if not top1_eligible and not top1_locked then
        return nil, nil, nil
    end

    local now = now_override or s.clock()
    local snap = Core.build_snapshot(s, now)
    if not snap then return nil, nil, nil end

    local top1_score = 0.0
    if top1_eligible and not Core.is_suppressed(s, top1.text, now) then
        top1_score = Core.score_candidate(s, snap, top1.text, top1_chars, top1_len)
    end

    local best_idx = nil
    local best_eff = -1.0
    local best_raw = 0.0
    local best_e, best_m, best_t = 0.0, 0.0, 0.0
    local rank2_score = 0.0

    for i = 2, n do
        local cand = window[i]
        if cand and cand.start == top1_start and cand._end == top1_end and candidate_type_eligible(cand) then
            local chars, len = split_pure_han(cand.text, cfg.max_term_len)
            if chars and len >= cfg.min_term_len and len <= cfg.max_term_len then
                if not Core.is_suppressed(s, cand.text, now) then
                    local raw, se, sm, st = Core.score_candidate(s, snap, cand.text, chars, len)
                    if i == 2 then
                        rank2_score = raw
                    end
                    local eff = raw - (i - 1) * cfg.rank_penalty
                    if eff > best_eff then
                        best_eff = eff
                        best_idx = i
                        best_raw = raw
                        best_e, best_m, best_t = se, sm, st
                    end
                end
            end
        end
    end

    if not best_idx or best_eff < cfg.rank2_threshold then
        return nil, nil, nil
    end

    local best_cand = window[best_idx]
    local best_clean_count = snap.exact_clean_count[best_cand.text] or 0

    local info = {
        from = best_idx,
        eff = best_eff,
        raw = best_raw,
        exact = best_e,
        morph = best_m,
        trans = best_t,
        top1_score = top1_score,
        clean_count = best_clean_count,
    }

    -- Promotion decision:
    -- 1) Strong, proven session term -> Rank-1:
    --    Strictly requires >= rank1_min_clean_count settled clean commits (>= undo_window_sec old,
    --    never suppressed) AND strong effective score + margin over Top-1, so a single accidental
    --    commit or rapid double-typo can NEVER hijack Rank-1 from Wanxiang's grammar model.
    if not top1_locked
        and best_clean_count >= cfg.rank1_min_clean_count
        and best_eff >= cfg.rank1_threshold
    then
        local req_margin = (top1_score >= cfg.active_top1_floor) and cfg.active_top1_margin or cfg.top1_margin
        if (best_eff - top1_score) >= req_margin then
            local promoted = window[best_idx]
            for j = best_idx, 2, -1 do
                window[j] = window[j - 1]
            end
            window[1] = promoted
            info.to = 1
            return "rank1", promoted, info
        end
    end

    -- 2) Safe Rank-2 promotion (never disturbs Space / Rank-1 muscle memory)
    if best_idx > 2 and not is_protected_pin(window[2]) and (best_eff - rank2_score) >= cfg.rank2_margin then
        local promoted = window[best_idx]
        for j = best_idx, 3, -1 do
            window[j] = window[j - 1]
        end
        window[2] = promoted
        info.to = 2
        return "rank2", promoted, info
    end

    return nil, nil, nil
end

------------------------------------------------------------
-- Rime Context Helpers
------------------------------------------------------------
local function is_special_context(ctx)
    if not ctx then return true end
    if ctx.get_option and ctx:get_option("ascii_mode") then
        return true
    end
    local code = ctx.input or ""
    if code == "" then return true end
    -- Skip Wanxiang command/reverse prefixes: / (symbols/shijian/commands), ` (reverse lookup)
    local b1 = byte(code, 1)
    if b1 == 47 or b1 == 96 then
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

local function has_predict_panel(ctx)
    if not ctx or not ctx.composition then return false end
    local comp = ctx.composition
    if comp.empty and comp:empty() then return false end
    local seg = comp.back and comp:back() or nil
    if not seg or not seg.has_tag then return false end
    return seg:has_tag("wanxiang_predict") or seg:has_tag("prediction")
end

local function is_preedit_starter_key(code)
    -- Plain lowercase a-z, '/', '`' start Rime composition in Wanxiang without committing to host app.
    return (code >= 0x61 and code <= 0x7a) or code == 0x2f or code == 0x60
end

------------------------------------------------------------
-- Rime UserDB Undo Helpers (pcall-guarded for Linux + Trime)
------------------------------------------------------------
local function decode_entry_code(mem, entry)
    if not mem or not mem.decode or not entry or not entry.code then
        return nil
    end
    local ok, dec = pcall(function() return mem:decode(entry.code) end)
    if not ok or type(dec) ~= "table" or #dec == 0 then
        return nil
    end
    return dec
end

local function lookup_userdb_commit_count(mem, text, code)
    if not mem or not mem.user_lookup or not mem.iter_user then
        return nil
    end
    if type(text) ~= "string" or text == "" or type(code) ~= "string" or code == "" then
        return nil
    end
    local ok, count = pcall(function()
        if not mem:user_lookup(code, false) then
            return 0
        end
        local max_c = 0
        for entry in mem:iter_user() do
            if entry and entry.text == text then
                local c = entry.commit_count or 0
                if c > max_c then
                    max_c = c
                end
            end
        end
        return max_c
    end)
    if not ok then
        return nil
    end
    return count
end

local function undo_userdb_entry(mem, text, code)
    if not mem or not mem.user_lookup or not mem.iter_user or not mem.update_userdict then
        return false
    end
    if type(text) ~= "string" or text == "" or type(code) ~= "string" or code == "" then
        return false
    end
    local ok, undone = pcall(function()
        if not mem:user_lookup(code, false) then
            return false
        end
        local hits = {}
        for entry in mem:iter_user() do
            if entry and entry.text == text then
                hits[#hits + 1] = entry
            end
        end
        if #hits == 0 then
            return false
        end
        local started = false
        if mem.start_session then
            started = mem:start_session() == true
        end
        local any = false
        for i = 1, #hits do
            if mem:update_userdict(hits[i], -1, "") then
                any = true
            end
        end
        if started and mem.finish_session then
            mem:finish_session()
        end
        return any
    end)
    return ok and undone or false
end

local function make_userdb_target(mem, text, dec_codes, max_word_len)
    if not mem or not dec_codes or #dec_codes == 0 then
        return nil
    end
    local chars, len = split_pure_han(text, max_word_len)
    if not chars or len < 2 or len > max_word_len then
        return nil
    end
    local code = table.concat(dec_codes, " ")
    if code == "" then
        return nil
    end
    local prev_c = lookup_userdb_commit_count(mem, text, code)
    if prev_c == nil then
        return nil
    end
    return {
        text = text,
        code = code,
        prev_c = prev_c,
    }
end

-- Extract committed words using Rime's segmentation/sentence entries when available,
-- falling back cleanly to ctx:get_commit_text().
-- When `mem` is provided, also snapshots pre-commit userdb commit counts (commit_notifier
-- runs before script_translator Memorize) so immediate BackSpace can cleanly undo
-- newly-created or fragile wrong entries without harming established vocabulary.
local function extract_committed_info(ctx, mem, max_word_len)
    if not ctx then return nil, nil end
    local text = ctx.get_commit_text and ctx:get_commit_text() or ""
    if text == "" then return nil, nil end

    max_word_len = max_word_len or DEFAULTS.userdb_max_word_len

    local comp = ctx.composition
    if comp and comp.toSegmentation then
        local segm = comp:toSegmentation()
        if segm and segm.size and segm.size > 0 then
            local parts = {}
            local per_word = {}
            local all_codes = {}
            local all_han_eligible = (mem ~= nil)
            local valid = true
            for i = 0, segm.size - 1 do
                local seg = segm:get_at(i)
                local cand = seg and seg.get_selected_candidate and seg:get_selected_candidate() or nil
                if cand then
                    local genuine = cand.get_genuine and cand:get_genuine() or cand
                    local eligible = candidate_type_eligible(cand)
                    local phrase = (mem and eligible and genuine and genuine.to_phrase) and genuine:to_phrase() or nil
                    local seg_dec = phrase and phrase.entry and decode_entry_code(mem, phrase.entry) or nil
                    if all_han_eligible then
                        if eligible and seg_dec then
                            for k = 1, #seg_dec do
                                all_codes[#all_codes + 1] = seg_dec[k]
                            end
                        else
                            all_han_eligible = false
                        end
                    end

                    local sentence = genuine and genuine.to_sentence and genuine:to_sentence() or nil
                    if sentence and sentence.entrys_size and sentence.entrys_size > 1
                        and sentence.text == cand.text and sentence.entrys
                    then
                        local last_idx = nil
                        for _, entry in ipairs(sentence.entrys) do
                            local part = entry and entry.text or ""
                            if part == "" then
                                valid = false
                                break
                            end
                            local idx = #parts + 1
                            parts[idx] = part
                            last_idx = idx
                            if mem and eligible then
                                local sub_dec = decode_entry_code(mem, entry)
                                local t = make_userdb_target(mem, part, sub_dec, max_word_len)
                                if t then
                                    per_word[idx] = append_unique_userdb_targets(per_word[idx], { t })
                                end
                            end
                        end
                        if valid and last_idx and mem and eligible and seg_dec then
                            local st = make_userdb_target(mem, sentence.text, seg_dec, max_word_len)
                            if st then
                                per_word[last_idx] = append_unique_userdb_targets(per_word[last_idx], { st })
                            end
                        end
                    elseif cand.text and cand.text ~= "" then
                        local idx = #parts + 1
                        parts[idx] = cand.text
                        if mem and eligible and seg_dec then
                            local pt = make_userdb_target(mem, cand.text, seg_dec, max_word_len)
                            if pt then
                                per_word[idx] = append_unique_userdb_targets(per_word[idx], { pt })
                            end
                        end
                    else
                        valid = false
                    end
                else
                    valid = false
                end
                if not valid then break end
            end
            if valid and #parts > 0 and table.concat(parts) == text then
                local userdb_info = nil
                if mem then
                    local full_targets = nil
                    if segm.size > 1 and all_han_eligible and #all_codes > 0 then
                        local ft = make_userdb_target(mem, text, all_codes, max_word_len)
                        if ft then
                            full_targets = { ft }
                        end
                    end
                    if next(per_word) ~= nil or full_targets then
                        userdb_info = {
                            per_word = per_word,
                            full = full_targets,
                        }
                    end
                end
                return parts, userdb_info
            end
        end
    end

    return { text }, nil
end

local function attach_or_create_state(env)
    local ctx = env.engine.context
    local config = env.engine.schema and env.engine.schema.config or nil
    local id = ctx:get_property(SESSION_PROPERTY)
    local s = (id and id ~= "") and sessions[id] or nil
    if not s then
        if not id or id == "" then
            session_serial = session_serial + 1
            id = tostring(session_serial)
            ctx:set_property(SESSION_PROPERTY, id)
        end
        s = Core.new_state(load_config(config))
        s.id = id
        sessions[id] = s
    else
        -- Refresh config if schema reloaded
        s.cfg = load_config(config)
    end
    env.state = s
    return s
end

------------------------------------------------------------
-- Rime Processor (P): commit observer + empty-preedit BackSpace undo
------------------------------------------------------------
local P = {}

function P.init(env)
    if env._mem then
        pcall(function() env._mem:disconnect() end)
        env._mem = nil
    end

    local s = attach_or_create_state(env)
    local ctx = env.engine.context
    local config = env.engine.schema and env.engine.schema.config or nil
    env._bs_keycode = (KeyEvent and KeyEvent("BackSpace").keycode) or BACKSPACE_KEYCODE

    local user_dict_enabled = read_bool(config, "translator/enable_user_dict", true)
    if s.cfg.enabled and s.cfg.userdb_undo_enabled and user_dict_enabled
        and type(Memory) == "function" and env.engine and env.engine.schema
    then
        local ok, mem = pcall(Memory, env.engine, env.engine.schema)
        if ok and mem then
            env._mem = mem
            s.userdb_undo_fn = function(text, code)
                return undo_userdb_entry(env._mem, text, code)
            end
        end
    end

    env._commit_conn = ctx.commit_notifier:connect(function(c)
        if not s.cfg.enabled then return end
        local mem = (s.cfg.userdb_undo_enabled and env._mem) or nil
        local words, userdb_info = extract_committed_info(c, mem, s.cfg.userdb_max_word_len)
        if words then
            Core.record_commit(s, words, nil, userdb_info)
        end
    end)
end

function P.func(key, env)
    local s = env.state
    if not s or not s.cfg.enabled then
        return K_NOOP
    end
    if key:release() then
        return K_NOOP
    end

    local code = key.keycode
    -- Ignore standalone modifier presses
    if code >= 0xffe1 and code <= 0xffee then
        return K_NOOP
    end

    local ctx = env.engine.context
    local ctrl, alt, super, shift
    if key.ctrl and key.alt and key.super and key.shift then
        ctrl = key:ctrl() == true
        alt = key:alt() == true
        super = key:super() == true
        shift = key:shift() == true
    else
        local mods = key.modifier or 0
        -- X11 modifier masks: Shift=1, Lock=2, Control=4, Alt/Mod1=8, NumLock=16, Mod4/Super=64
        shift = (floor(mods / 1) % 2) == 1
        ctrl = (floor(mods / 4) % 2) == 1
        alt = (floor(mods / 8) % 2) == 1
        super = (floor(mods / 64) % 2) == 1
    end
    local plain = not ctrl and not alt and not super and not shift

    local composing = ctx:is_composing()
    local input = ctx.input or ""
    local in_preedit = composing or input ~= ""
    local predict_open = has_predict_panel(ctx)

    -- 1. Plain BackSpace
    if plain and code == (env._bs_keycode or BACKSPACE_KEYCODE) then
        if not in_preedit and not predict_open then
            Core.on_empty_backspace(s)
        end
        -- While in_preedit or predict_open, BackSpace edits/aborts preedit or dismisses the
        -- predict panel without erasing committed host-app text: keep undo_tail intact!
        return K_NOOP
    end

    if #s.undo_tail == 0 then
        return K_NOOP
    end

    -- 2. Active Rime preedit: keys act on preedit (commits update undo_tail via commit_notifier;
    --    aborts via Escape/BackSpace leave host-app text untouched). Keep undo_tail intact!
    if in_preedit then
        return K_NOOP
    end

    local ascii_mode = (ctx.get_option and ctx:get_option("ascii_mode")) == true

    -- 3. Wanxiang predict panel open (input == ""): Escape dismisses panel, digits/space commit,
    --    Chinese printable starter clears panel and starts composing.
    if predict_open then
        if plain and (code == ESCAPE_KEYCODE
            or (code >= 0x30 and code <= 0x39)
            or code == 0x20
            or (not ascii_mode and is_preedit_starter_key(code)))
        then
            return K_NOOP
        end
        Core.clear_undo(s)
        return K_NOOP
    end

    -- 4. Idle empty preedit: starting a new Chinese preedit (e.g. reflexively pressing next key
    --    before realizing previous commit was wrong and aborting it) does NOT alter host-app text.
    if not ascii_mode and plain and is_preedit_starter_key(code) then
        return K_NOOP
    end

    -- Any navigation, shortcut, direct ASCII, Return, Space, or punctuation breaks cursor alignment.
    Core.clear_undo(s)
    return K_NOOP
end

function P.fini(env)
    if env._commit_conn then
        pcall(function() env._commit_conn:disconnect() end)
        env._commit_conn = nil
    end
    local s = env.state
    if s then
        s.userdb_undo_fn = nil
        if sessions[s.id] == s then
            sessions[s.id] = nil
        end
    end
    if env._mem then
        pcall(function() env._mem:disconnect() end)
        env._mem = nil
    end
    env.state = nil
end

------------------------------------------------------------
-- Rime Filter (F): bounded top-K conservative context reranker
------------------------------------------------------------
local F = {}

function F.init(env)
    attach_or_create_state(env)
end

function F.func(input, env)
    local s = env.state
    local ctx = env.engine and env.engine.context or nil
    if not s or not s.cfg.enabled or s.active_count <= 0 then
        if ctx and ctx.set_property then
            ctx:set_property(RERANK_META_PROPERTY, "")
        end
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    if is_special_context(ctx) then
        if ctx and ctx.set_property then
            ctx:set_property(RERANK_META_PROPERTY, "")
        end
        for cand in input:iter() do
            yield(cand)
        end
        return
    end

    local limit = s.cfg.window_size
    local window = {}
    local iter, source, control = input:iter()
    for i = 1, limit do
        control = iter(source, control)
        if not control then break end
        window[i] = control
    end

    local n = #window
    local reranked = false
    if n >= 2 then
        local action, promoted, info = Core.rerank_window(s, window)
        if action and promoted and info then
            reranked = true
            if ctx and ctx.set_property then
                ctx:set_property(
                    RERANK_META_PROPERTY,
                    string.format(
                        "%s\t%s\t%d\t%d\t%.3f\t%.3f\t%.3f\t%.3f\t%s",
                        ctx.input or "",
                        action,
                        info.from or 0,
                        info.to or 0,
                        info.eff or 0.0,
                        info.exact or 0.0,
                        info.morph or 0.0,
                        info.trans or 0.0,
                        promoted.text or ""
                    )
                )
            end
            if s.cfg.debug_comment then
                local tag = string.format(
                    "[ctx%d:%.2f e=%.2f m=%.2f t=%.2f]",
                    info.to, info.eff, info.exact, info.morph, info.trans
                )
                local existing = promoted.comment or ""
                promoted.comment = (existing ~= "") and (existing .. " " .. tag) or tag
            end
        end
    end
    if not reranked and ctx and ctx.set_property then
        ctx:set_property(RERANK_META_PROPERTY, "")
    end

    for i = 1, n do
        yield(window[i])
    end

    if n == limit then
        for cand in iter, source, control do
            yield(cand)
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
    _defaults = DEFAULTS,
    _split_pure_han = split_pure_han,
}
