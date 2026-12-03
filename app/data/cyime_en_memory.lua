--[[
  CyIME Lite 优化版 cyime_en_memory.lua：
  - 增加 tags_match：非纯英文字母、长度 <2、或既无大写又未命中任何记住/降权词索引时，
    Rime 整个跳过该 Lua 滤镜，不创建 LuaTranslation 协程、不进 Lua 循环。
  - 消除每键 io.open/seek/read/close 磁盘系统调用：首次加载后常驻内存并构建
    exact 哈希表与 2 字母前缀分桶索引；仅在 commit 写入或间隔 >=10s 时再校验文件变化。
--]]
local FILE = "/cyime_en_memory.txt"
local DEMOTED_FILE = "/cyime_en_demoted.txt"
local MAX_PREFIX = 2
local MAX_WORDS = 2000
local RELOAD_CHECK_INTERVAL_SEC = 10

local cache = {
    key = nil,
    loaded = false,
    checked_at = 0,
    words = {},
    exact_lower = {},
    exact_case = {},
    prefix2_lower = {},
    prefix2_case = {},
}

local demoted_cache = {
    key = nil,
    loaded = false,
    checked_at = 0,
    words = {},
    non_empty = false,
    prefix2 = {},
}

local function rebuild_word_index(words)
    local exact_lower, exact_case = {}, {}
    local prefix2_lower, prefix2_case = {}, {}
    local seen = {}
    -- 新词在后，倒序扫描保证越新优先级越高
    for i = #words, 1, -1 do
        local w = words[i]
        if not seen[w] then
            seen[w] = true
            local lw = w:lower()
            if not exact_lower[lw] then exact_lower[lw] = w end
            if not exact_case[w] then exact_case[w] = w end
            if #w >= 2 then
                local p2l = lw:sub(1, 2)
                local b1 = prefix2_lower[p2l]
                if not b1 then b1 = {}; prefix2_lower[p2l] = b1 end
                b1[#b1 + 1] = w

                local p2c = w:sub(1, 2)
                local b2 = prefix2_case[p2c]
                if not b2 then b2 = {}; prefix2_case[p2c] = b2 end
                b2[#b2 + 1] = w
            end
        end
    end
    cache.words = words
    cache.exact_lower = exact_lower
    cache.exact_case = exact_case
    cache.prefix2_lower = prefix2_lower
    cache.prefix2_case = prefix2_case
end

local function load_words(force)
    local now = os.time()
    if not force and cache.loaded and (now - cache.checked_at) < RELOAD_CHECK_INTERVAL_SEC then
        return cache
    end
    cache.checked_at = now
    local dir = rime_api and rime_api.get_user_data_dir and rime_api.get_user_data_dir()
    if not dir then
        cache.loaded = true
        return cache
    end
    local f = io.open(dir .. FILE, "r")
    if not f then
        if cache.key ~= nil or not cache.loaded then
            cache.key = nil
            rebuild_word_index({})
        end
        cache.loaded = true
        return cache
    end
    local size = f:seek("end") or 0
    f:seek("set", math.max(0, size - 64))
    local key = size .. ":" .. (f:read("*a") or "")
    if key ~= cache.key or not cache.loaded then
        f:seek("set", 0)
        local words = {}
        for line in f:lines() do
            local w = line:match("^%s*(%a+%d*)%s*$")
            if w then words[#words + 1] = w end
        end
        cache.key = key
        rebuild_word_index(words)
    end
    f:close()
    cache.loaded = true
    return cache
end

local function load_demoted(force)
    local now = os.time()
    if not force and demoted_cache.loaded and (now - demoted_cache.checked_at) < RELOAD_CHECK_INTERVAL_SEC then
        return demoted_cache
    end
    demoted_cache.checked_at = now
    local dir = rime_api and rime_api.get_user_data_dir and rime_api.get_user_data_dir()
    if not dir then
        demoted_cache.loaded = true
        return demoted_cache
    end
    local f = io.open(dir .. DEMOTED_FILE, "r")
    if not f then
        if demoted_cache.key ~= nil or not demoted_cache.loaded then
            demoted_cache.key = nil
            demoted_cache.words = {}
            demoted_cache.non_empty = false
            demoted_cache.prefix2 = {}
        end
        demoted_cache.loaded = true
        return demoted_cache
    end
    local size = f:seek("end") or 0
    f:seek("set", math.max(0, size - 64))
    local key = size .. ":" .. (f:read("*a") or "")
    if key ~= demoted_cache.key or not demoted_cache.loaded then
        f:seek("set", 0)
        local words = {}
        local prefix2 = {}
        local non_empty = false
        for line in f:lines() do
            local w = line:match("^%s*(%a+)%s*$")
            if w then
                local lw = w:lower()
                words[lw] = true
                non_empty = true
                if #lw >= 2 then prefix2[lw:sub(1, 2)] = true end
            end
        end
        demoted_cache.key = key
        demoted_cache.words = words
        demoted_cache.non_empty = non_empty
        demoted_cache.prefix2 = prefix2
    end
    f:close()
    demoted_cache.loaded = true
    return demoted_cache
end

local function undemote(word)
    local lower = word:lower()
    local dc = load_demoted(false)
    if not dc.words[lower] then return end
    local dir = rime_api and rime_api.get_user_data_dir and rime_api.get_user_data_dir()
    if not dir then return end
    local f = io.open(dir .. DEMOTED_FILE, "r")
    if not f then return end
    local kept = {}
    for line in f:lines() do
        local w = line:match("^%s*(%a+)%s*$")
        if w and w:lower() ~= lower then kept[#kept + 1] = w:lower() end
    end
    f:close()
    local tmp = dir .. DEMOTED_FILE .. ".tmp"
    local out = io.open(tmp, "w")
    if not out then return end
    for _, w in ipairs(kept) do out:write(w, "\n") end
    out:close()
    os.remove(dir .. DEMOTED_FILE)
    os.rename(tmp, dir .. DEMOTED_FILE)
    demoted_cache.key = nil
    load_demoted(true)
end

local function english_first(cand, upper)
    if upper then return true end
    return cand ~= nil and cand.text:match("^%a[%a%d'%-%._]*$") ~= nil
end

local function remember(word)
    local dir = rime_api and rime_api.get_user_data_dir and rime_api.get_user_data_dir()
    if not dir then return end
    local c = load_words(false)
    local words = c.words
    if words[#words] == word then return end
    if #words + 1 <= MAX_WORDS * 2 then
        local f = io.open(dir .. FILE, "a")
        if not f then return end
        f:write(word, "\n")
        f:close()
        cache.key = nil
        load_words(true)
        return
    end
    local kept, seen = {}, {}
    kept[1] = word
    seen[word:lower()] = true
    for i = #words, 1, -1 do
        local w = words[i]
        local k = w:lower()
        if not seen[k] then
            seen[k] = true
            kept[#kept + 1] = w
            if #kept >= MAX_WORDS then break end
        end
    end
    local tmp = dir .. FILE .. ".tmp"
    local f = io.open(tmp, "w")
    if not f then return end
    for i = #kept, 1, -1 do f:write(kept[i], "\n") end
    f:close()
    os.remove(dir .. FILE)
    os.rename(tmp, dir .. FILE)
    cache.key = nil
    load_words(true)
end

local function init(env)
    load_words(true)
    load_demoted(true)
    env.commit_connection = env.engine.context.commit_notifier:connect(function(ctx)
        if ctx:get_option("_cyime_incognito") then return end
        local text = ctx:get_commit_text()
        if #text < 2 or #text > 40 or not text:match("^%a+%d*$") then return end
        local code = ctx.input
        if not code:match("^%a+$") then return end
        local letters = text:match("^%a+")
        if letters:lower() ~= code:lower() then return end
        if text:find("%d") then
            remember(text)
            return
        end
        undemote(text)
        if text:find("%u") then remember(text) end
    end)
end

local function fini(env)
    if env.commit_connection then env.commit_connection:disconnect() end
end

local function match_words(code, is_english_schema)
    local c = load_words(false)
    local lower = code:lower()
    local upper = code:find("%u") ~= nil
    local typed = upper and code or lower
    local exact = upper and c.exact_case[typed] or c.exact_lower[typed]
    local prefixes = {}
    local min_prefix = is_english_schema and 2 or 3
    if #lower >= min_prefix then
        local bucket = upper and c.prefix2_case[typed:sub(1, 2)] or c.prefix2_lower[lower:sub(1, 2)]
        if bucket then
            local n = #typed
            for i = 1, #bucket do
                local w = bucket[i]
                local lw = upper and w or w:lower()
                if lw ~= typed and lw:sub(1, n) == typed then
                    prefixes[#prefixes + 1] = w
                    if #prefixes >= MAX_PREFIX then break end
                end
            end
        end
    end
    return exact, prefixes, upper
end

local function tags_match(seg, env)
    local code = env.engine.context.input
    local len = #code
    if len < 2 or len > 40 or not code:match("^%a+$") then
        return false
    end
    -- 大写字母开头或含大写：需要走英文优先排序
    if code:find("%u") ~= nil then
        return true
    end
    local is_en = env.engine.schema.schema_id == "cyime_english"
    -- 命中用户降权词表
    if not is_en then
        local dc = load_demoted(false)
        if dc.non_empty and dc.prefix2[code:sub(1, 2)] then
            return true
        end
    end
    -- 命中已记住英文词的精确匹配或前缀匹配
    local exact, prefixes = match_words(code, is_en)
    return exact ~= nil or #prefixes > 0
end

local function remembered_order(input, env, yield)
    local code = env.engine.context.input
    if #code < 2 or #code > 40 or not code:match("^%a+$") then
        for cand in input:iter() do yield(cand) end
        return
    end
    local is_en = env.engine.schema.schema_id == "cyime_english"
    local exact, prefixes, upper = match_words(code, is_en)
    if not exact and #prefixes == 0 and not upper then
        for cand in input:iter() do yield(cand) end
        return
    end

    local head, rest_started = {}, false
    local function emit_head()
        local offset = english_first(head[1], upper) and 0 or 4
        local own
        if not exact and upper and #code >= 2 then
            for _, cand in ipairs(head) do
                if cand.text == code then exact, own = code, cand break end
            end
        end
        local out, inserted = {}, {}
        local function add(text)
            if inserted[text] then return end
            inserted[text] = true
            out[#out + 1] = (own and own.text == text) and own or Candidate("cyime_en", 0, #code, text, "")
        end
        local slots = {}
        if exact then slots[1 + offset] = { exact } end
        if #prefixes > 0 then slots[3 + offset] = prefixes end
        local pos, i = 1, 1
        while i <= #head or next(slots) do
            if slots[pos] then
                for _, text in ipairs(slots[pos]) do add(text) end
                slots[pos] = nil
            elseif i <= #head then
                if not inserted[head[i].text] then out[#out + 1] = head[i] end
                i = i + 1
            else
                for k, list in pairs(slots) do
                    for _, text in ipairs(list) do add(text) end
                    slots[k] = nil
                end
            end
            pos = #out + 1
        end
        for _, cand in ipairs(out) do yield(cand) end
        return inserted
    end

    local inserted
    for cand in input:iter() do
        if rest_started then
            if not inserted[cand.text] then yield(cand) end
        else
            head[#head + 1] = cand
            if #head >= 4 then
                inserted = emit_head()
                rest_started = true
            end
        end
    end
    if not rest_started then emit_head() end
end

local function cyime_en_memory(input, env)
    local code = env.engine.context.input
    local dc = (code:match("^%l+$") and env.engine.schema.schema_id ~= "cyime_english") and load_demoted(false) or nil
    if not dc or not dc.non_empty then
        remembered_order(input, env, yield)
        return
    end
    local demoted = dc.words
    local held, emitted = {}, 0
    local typed_demoted = demoted[code] == true
    local function emit(cand)
        local lower = cand.text:match("^%a+$") and cand.text:lower()
        if emitted < 4 and lower and (demoted[lower] or (typed_demoted and lower:sub(1, #code) == code)) then
            held[#held + 1] = cand
            return
        end
        yield(cand)
        emitted = emitted + 1
        if emitted == 4 then
            for _, h in ipairs(held) do yield(h) end
            held = {}
        end
    end
    remembered_order(input, env, emit)
    for _, h in ipairs(held) do yield(h) end
end

return { init = init, func = cyime_en_memory, fini = fini, tags_match = tags_match }
