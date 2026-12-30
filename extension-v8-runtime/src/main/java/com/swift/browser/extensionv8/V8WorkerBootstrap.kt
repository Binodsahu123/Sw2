package com.swift.browser.extensionv8

import org.json.JSONObject

/**
 * Canonical worker-global bootstrap used exclusively by the Native V8 MV3 runtime.
 *
 * The JVM WebView worker implementation is retained only under test sources.
 */
object V8WorkerBootstrap {
    fun buildDefaultBootstrapScript(
        extensionId: String,
        manifestJson: String = "{}",
        messagesJson: String = "{}",
        grantedPermissionsJson: String? = null
    ): String {
            val manifestLiteral = JSONObject.quote(if (manifestJson.isBlank()) "{}" else manifestJson)
            val messagesLiteral = JSONObject.quote(if (messagesJson.isBlank()) "{}" else messagesJson)
            val grantedPermsLiteral = if (grantedPermissionsJson == null) "null" else JSONObject.quote(grantedPermissionsJson)
            return """
                (function(global) {
                    global.self = global;
                    global.globalThis = global;

                    // Minimal Intl fallback for V8 builds where JS Intl global is absent
                    if (typeof global.Intl !== 'object' || global.Intl === null) {
                        global.Intl = {
                            DateTimeFormat: function(locale, opts) {
                                return {
                                    format: function(d) { return new Date(d !== undefined ? d : Date.now()).toString(); },
                                    resolvedOptions: function() {
                                        return { locale: (typeof locale === 'string' && locale) ? locale : 'en-US', timeZone: 'UTC', calendar: 'gregory' };
                                    }
                                };
                            },
                            NumberFormat: function(locale, opts) {
                                return {
                                    format: function(n) { return String(n); },
                                    resolvedOptions: function() {
                                        return { locale: (typeof locale === 'string' && locale) ? locale : 'en-US' };
                                    }
                                };
                            },
                            Collator: function(locale, opts) {
                                return {
                                    compare: function(a, b) {
                                        var sa = String(a), sb = String(b);
                                        return sa < sb ? -1 : (sa > sb ? 1 : 0);
                                    },
                                    resolvedOptions: function() {
                                        return { locale: (typeof locale === 'string' && locale) ? locale : 'en-US' };
                                    }
                                };
                            },
                            getCanonicalLocales: function(locales) {
                                if (locales === undefined) return [];
                                return Array.isArray(locales) ? locales.map(String) : [String(locales)];
                            }
                        };
                    }

                    // Fallback RegExp wrapper for ICU-less V8 builds where new RegExp("\\p{...}", "u")
                    // throws "Invalid property name". Zero overhead when native RegExp succeeds.
                    if (typeof global.RegExp === 'function' && !global.RegExp.__orionUnicodePatched) {
                        var __OrigRegExp = global.RegExp;
                        var __unicodePropRanges = {
                            extended_pictographic: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}\\u{2300}-\\u{23FF}\\u{2B00}-\\u{2BFF}\\u{FE0F}\\u{203C}\\u{2049}\\u{2122}\\u{2139}\\u{2194}-\\u{21AA}\\u{2934}\\u{2935}\\u{3030}\\u{303D}\\u{3297}\\u{3299}',
                            extpict: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}\\u{2300}-\\u{23FF}\\u{2B00}-\\u{2BFF}\\u{FE0F}\\u{203C}\\u{2049}\\u{2122}\\u{2139}\\u{2194}-\\u{21AA}\\u{2934}\\u{2935}\\u{3030}\\u{303D}\\u{3297}\\u{3299}',
                            emoji: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}\\u{2300}-\\u{23FF}\\u{2B00}-\\u{2BFF}\\u{FE0F}\\u{203C}\\u{2049}\\u{2122}\\u{2139}\\u{2194}-\\u{21AA}\\u{2934}\\u{2935}\\u{3030}\\u{303D}\\u{3297}\\u{3299}',
                            emoji_presentation: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}\\u{2300}-\\u{23FF}\\u{2B00}-\\u{2BFF}\\u{FE0F}',
                            epres: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}\\u{2300}-\\u{23FF}\\u{2B00}-\\u{2BFF}\\u{FE0F}',
                            emoji_modifier: '\\u{1F3FB}-\\u{1F3FF}',
                            emod: '\\u{1F3FB}-\\u{1F3FF}',
                            emoji_modifier_base: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}',
                            ebase: '\\u{1F000}-\\u{1FAFF}\\u{2600}-\\u{27BF}',
                            emoji_component: '\\u{1F3FB}-\\u{1F3FF}\\u{200D}\\u{FE0F}\\u{20E3}',
                            ecomp: '\\u{1F3FB}-\\u{1F3FF}\\u{200D}\\u{FE0F}\\u{20E3}',
                            l: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            letter: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            alphabetic: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            alpha: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            id_start: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            xid_start: 'A-Za-z\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0530-\\u058F\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            id_continue: 'A-Za-z0-9_\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            xid_continue: 'A-Za-z0-9_\\u00C0-\\u024F\\u0370-\\u03FF\\u0400-\\u04FF\\u0590-\\u05FF\\u0600-\\u06FF\\u0900-\\u097F\\u3040-\\u30FF\\u3400-\\u9FFF\\uAC00-\\uD7AF',
                            ll: 'a-z\\u00DF-\\u00F6\\u00F8-\\u00FF',
                            lowercase_letter: 'a-z\\u00DF-\\u00F6\\u00F8-\\u00FF',
                            lu: 'A-Z\\u00C0-\\u00D6\\u00D8-\\u00DE',
                            uppercase_letter: 'A-Z\\u00C0-\\u00D6\\u00D8-\\u00DE',
                            n: '0-9\\u00B2\\u00B3\\u00B9\\u00BC-\\u00BE\\u0660-\\u0669\\u0966-\\u096F',
                            nd: '0-9',
                            decimal_number: '0-9',
                            digit: '0-9',
                            number: '0-9\\u00B2\\u00B3\\u00B9\\u00BC-\\u00BE\\u0660-\\u0669\\u0966-\\u096F',
                            z: ' \\t\\r\\n\\f\\v\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000',
                            zs: ' \\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000',
                            white_space: ' \\t\\r\\n\\f\\v\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000',
                            wspace: ' \\t\\r\\n\\f\\v\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000',
                            space: ' \\t\\r\\n\\f\\v\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000',
                            p: '\\x21-\\x23\\x25-\\x2A\\x2C-\\x2F\\x3A\\x3B\\x3F\\x40\\x5B-\\x5D\\x5F\\x7B\\x7D\\u00A1\\u00A7\\u00AB\\u00B6\\u00B7\\u00BB\\u00BF\\u2010-\\u2027\\u2030-\\u205E',
                            punctuation: '\\x21-\\x23\\x25-\\x2A\\x2C-\\x2F\\x3A\\x3B\\x3F\\x40\\x5B-\\x5D\\x5F\\x7B\\x7D\\u00A1\\u00A7\\u00AB\\u00B6\\u00B7\\u00BB\\u00BF\\u2010-\\u2027\\u2030-\\u205E',
                            punct: '\\x21-\\x23\\x25-\\x2A\\x2C-\\x2F\\x3A\\x3B\\x3F\\x40\\x5B-\\x5D\\x5F\\x7B\\x7D\\u00A1\\u00A7\\u00AB\\u00B6\\u00B7\\u00BB\\u00BF\\u2010-\\u2027\\u2030-\\u205E',
                            s: '\\x24\\x2B\\x3C-\\x3E\\x5E\\x60\\x7C\\x7E\\u00A2-\\u00A6\\u00A8\\u00A9\\u00AC\\u00AE-\\u00B1\\u00B4\\u00B8\\u00D7\\u00F7\\u20A0-\\u20CF\\u2100-\\u214F\\u2190-\\u21FF\\u2200-\\u22FF\\u2300-\\u23FF\\u2500-\\u27BF\\u2B00-\\u2BFF\\u{1F000}-\\u{1FAFF}',
                            symbol: '\\x24\\x2B\\x3C-\\x3E\\x5E\\x60\\x7C\\x7E\\u00A2-\\u00A6\\u00A8\\u00A9\\u00AC\\u00AE-\\u00B1\\u00B4\\u00B8\\u00D7\\u00F7\\u20A0-\\u20CF\\u2100-\\u214F\\u2190-\\u21FF\\u2200-\\u22FF\\u2300-\\u23FF\\u2500-\\u27BF\\u2B00-\\u2BFF\\u{1F000}-\\u{1FAFF}',
                            m: '\\u0300-\\u036F\\u0483-\\u0489\\u0591-\\u05BD\\u064B-\\u065F\\u0900-\\u0903\\u093A-\\u094F\\u20D0-\\u20FF\\uFE00-\\uFE0F',
                            mark: '\\u0300-\\u036F\\u0483-\\u0489\\u0591-\\u05BD\\u064B-\\u065F\\u0900-\\u0903\\u093A-\\u094F\\u20D0-\\u20FF\\uFE00-\\uFE0F',
                            c: '\\x00-\\x1F\\x7F-\\x9F\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF',
                            cc: '\\x00-\\x1F\\x7F-\\x9F',
                            cf: '\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF',
                            control: '\\x00-\\x1F\\x7F-\\x9F\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF',
                            format: '\\x00-\\x1F\\x7F-\\x9F\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u206F\\uFEFF',
                            han: '\\u3400-\\u4DBF\\u4E00-\\u9FFF\\u{20000}-\\u{2A6DF}',
                            hani: '\\u3400-\\u4DBF\\u4E00-\\u9FFF\\u{20000}-\\u{2A6DF}',
                            hiragana: '\\u3040-\\u309F',
                            hira: '\\u3040-\\u309F',
                            katakana: '\\u30A0-\\u30FF',
                            kana: '\\u30A0-\\u30FF',
                            cyrillic: '\\u0400-\\u04FF',
                            cyrl: '\\u0400-\\u04FF',
                            arabic: '\\u0600-\\u06FF',
                            arab: '\\u0600-\\u06FF',
                            devanagari: '\\u0900-\\u097F',
                            deva: '\\u0900-\\u097F',
                            latin: 'A-Za-z\\u00C0-\\u024F',
                            latn: 'A-Za-z\\u00C0-\\u024F',
                            ascii: '\\x00-\\x7F',
                            ascii_hex_digit: '0-9A-Fa-f',
                            hex_digit: '0-9A-Fa-f',
                            any: '\\x00-\\u{10FFFF}'
                        };
                        function __sanitizeUnicodePropPattern(src) {
                            var out = '';
                            var inClass = false;
                            for (var i = 0; i < src.length; i++) {
                                var ch = src.charAt(i);
                                if (ch !== '\\') {
                                    if (ch === '[') inClass = true;
                                    else if (ch === ']') inClass = false;
                                    out += ch;
                                    continue;
                                }
                                var next = src.charAt(i + 1);
                                if ((next === 'p' || next === 'P') && src.charAt(i + 2) === '{') {
                                    var end = src.indexOf('}', i + 3);
                                    if (end !== -1 && end - (i + 3) <= 64) {
                                        var raw = src.slice(i + 3, end).trim().toLowerCase();
                                        var eq = raw.indexOf('=');
                                        if (eq !== -1) raw = raw.slice(eq + 1).trim();
                                        var range = __unicodePropRanges[raw] || '';
                                        var neg = next === 'P';
                                        if (!range) {
                                            out += inClass ? '' : (neg ? '[\\s\\S]' : '[^\\s\\S]');
                                        } else if (inClass) {
                                            out += neg ? '' : range;
                                        } else {
                                            out += (neg ? '[^' : '[') + range + ']';
                                        }
                                        i = end;
                                        continue;
                                    }
                                }
                                out += ch + next;
                                i++;
                            }
                            return out;
                        }
                        var __PatchedRegExp = function RegExp(pattern, flags) {
                            if (!(this instanceof __PatchedRegExp) && pattern instanceof __OrigRegExp && flags === undefined) {
                                return pattern;
                            }
                            try {
                                return flags === undefined ? new __OrigRegExp(pattern) : new __OrigRegExp(pattern, flags);
                            } catch (err) {
                                var msg = err && err.message ? String(err.message) : '';
                                if (typeof pattern === 'string' &&
                                    (msg.indexOf('Invalid property name') !== -1 || msg.indexOf('Invalid Unicode property') !== -1)) {
                                    var sanitized = __sanitizeUnicodePropPattern(pattern);
                                    if (sanitized !== pattern) {
                                        return flags === undefined ? new __OrigRegExp(sanitized) : new __OrigRegExp(sanitized, flags);
                                    }
                                }
                                throw err;
                            }
                        };
                        __PatchedRegExp.prototype = __OrigRegExp.prototype;
                        try { Object.setPrototypeOf(__PatchedRegExp, __OrigRegExp); } catch (_) {}
                        __PatchedRegExp.__orionUnicodePatched = true;
                        global.RegExp = __PatchedRegExp;
                    }

                    function __safeStringify(val, preferNativeFast) {
                        if (preferNativeFast) {
                            try {
                                return JSON.stringify(val);
                            } catch (_) {}
                        }
                        var ancestors = [];
                        var ancestorSet = (typeof Set === 'function') ? new Set() : null;
                        return JSON.stringify(val, function(k, v) {
                            if (typeof v === 'bigint') return v.toString();
                            if (v instanceof Error) {
                                return {
                                    name: String(v.name || 'Error'),
                                    message: String(v.message || ''),
                                    stack: String(v.stack || '')
                                };
                            }
                            if (typeof v === 'object' && v !== null) {
                                var holder = this;
                                while (ancestors.length > 0 && ancestors[ancestors.length - 1] !== holder) {
                                    var popped = ancestors.pop();
                                    if (ancestorSet) ancestorSet.delete(popped);
                                }
                                if (ancestorSet ? ancestorSet.has(v) : (ancestors.indexOf(v) !== -1)) {
                                    return '[Circular]';
                                }
                                ancestors.push(v);
                                if (ancestorSet) ancestorSet.add(v);
                            }
                            return v;
                        });
                    }

                    function __uint8ToBase64(bytes) {
                        if (!bytes || bytes.length === 0) return '';
                        var CHUNK = 0x8000;
                        var parts = [];
                        for (var i = 0; i < bytes.length; i += CHUNK) {
                            var sub = bytes.subarray(i, Math.min(i + CHUNK, bytes.length));
                            parts.push(String.fromCharCode.apply(null, sub));
                        }
                        return global.btoa(parts.join(''));
                    }

                    function __base64ToUint8(b64) {
                        if (!b64) return new Uint8Array(0);
                        var bin = global.atob(String(b64));
                        var out = new Uint8Array(bin.length);
                        for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
                        return out;
                    }

                    // 1. Base64 encoding/decoding utilities (Web Worker standards)
                    var _b64chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=';
                    global.btoa = global.btoa || function(input) {
                        var str = String(input);
                        var output = '';
                        for (var block = 0, charCode, i = 0, map = _b64chars;
                             str.charAt(i | 0) || (map = '=', i % 1);
                             output += map.charAt(63 & block >> 8 - i % 1 * 8)) {
                            charCode = str.charCodeAt(i += 3/4);
                            if (charCode > 0xFF) {
                                throw new Error("'btoa' failed: The string to be encoded contains characters outside of the Latin1 range.");
                            }
                            block = block << 8 | charCode;
                        }
                        return output;
                    };
                    global.atob = global.atob || function(input) {
                        var str = String(input).replace(/[\t\n\f\r ]+/g, '').replace(/[=]+$/, '');
                        if (str.length % 4 === 1 || /[^A-Za-z0-9+/]/.test(str)) {
                            throw new Error("'atob' failed: The string to be decoded is not correctly encoded.");
                        }
                        var output = '';
                        for (var bc = 0, bs = 0, buffer, i = 0;
                             buffer = str.charAt(i++);
                             ~buffer && (bs = bc % 4 ? bs * 64 + buffer : buffer,
                               bc++ % 4) ? output += String.fromCharCode(255 & bs >> (-2 * bc & 6)) : 0
                            ) {
                            buffer = _b64chars.indexOf(buffer);
                        }
                        return output;
                    };

                    // 2. Console implementation
                    function __formatConsoleArgs(rawArgs) {
                        var list = Array.prototype.slice.call(rawArgs);
                        return list.map(function(a) {
                            if (a === null) return 'null';
                            if (a === undefined) return 'undefined';
                            if (typeof a === 'bigint') return a.toString();
                            if (a instanceof Error) return a.stack || a.message || String(a);
                            if (typeof a === 'object') {
                                try { return __safeStringify(a); } catch (_) { return String(a); }
                            }
                            return String(a);
                        }).join(' ');
                    }
                    global.console = {
                        log: function() { __orionNativeConsole('log', __formatConsoleArgs(arguments)); },
                        info: function() { __orionNativeConsole('info', __formatConsoleArgs(arguments)); },
                        warn: function() { __orionNativeConsole('warn', __formatConsoleArgs(arguments)); },
                        error: function() { __orionNativeConsole('error', __formatConsoleArgs(arguments)); },
                        debug: function() { __orionNativeConsole('debug', __formatConsoleArgs(arguments)); }
                    };

                    // 3. Timers
                    var __nextTimerId = 1;
                    var __timerMap = {};

                    global.setTimeout = function(fn, delay) {
                        var extraArgs = Array.prototype.slice.call(arguments, 2);
                        var id = __nextTimerId++;
                        __timerMap[id] = { fn: fn, args: extraArgs, isInterval: false };
                        __orionNativeSetTimer(false, Math.max(0, delay || 0), id);
                        return id;
                    };

                    global.clearTimeout = function(id) {
                        delete __timerMap[id];
                        __orionNativeClearTimer(id);
                    };

                    global.setInterval = function(fn, period) {
                        var extraArgs = Array.prototype.slice.call(arguments, 2);
                        var id = __nextTimerId++;
                        __timerMap[id] = { fn: fn, args: extraArgs, isInterval: true };
                        __orionNativeSetTimer(true, Math.max(0, period || 0), id);
                        return id;
                    };

                    global.clearInterval = function(id) {
                        global.clearTimeout(id);
                    };

                    global.__orionFireTimer = function(id) {
                        var item = __timerMap[id];
                        if (!item) return;
                        if (!item.isInterval) {
                            delete __timerMap[id];
                        }
                        try {
                            if (typeof item.fn === 'function') {
                                item.fn.apply(null, item.args);
                            } else if (typeof item.fn === 'string') {
                                (new Function(item.fn))();
                            }
                        } catch (e) {
                            console.error('Timer execution error: ' + (e.stack || e.message || e));
                        }
                    };

                    // 4. Microtasks
                    // Use V8's native Promise microtask queue. The previous JS-side array was
                    // never guaranteed to drain at every checkpoint and could reorder Promise jobs.
                    global.queueMicrotask = function(fn) {
                        if (typeof fn !== 'function') throw new TypeError('queueMicrotask callback must be a function');
                        Promise.resolve().then(fn);
                    };

                    // Kept as a compatibility no-op for older Orion bridge callers. Native V8
                    // checkpoints are driven by the C++ context after each worker turn/event.
                    global.__orionDrainMicrotasks = function() {};

                    // 5. Host bridge async request/response
                    var __reqCounter = 1;
                    var __pendingCalls = {};

                    function __clearHostCallTimeout(pending) {
                        if (pending && pending.timeoutId !== undefined && pending.timeoutId !== null) {
                            try { global.clearTimeout(pending.timeoutId); } catch (_) {}
                            pending.timeoutId = null;
                        }
                    }

                    function __completeHostCallError(reqId, errorMessage) {
                        var pending = __pendingCalls[reqId];
                        if (!pending) return;
                        delete __pendingCalls[reqId];
                        __clearHostCallTimeout(pending);
                        if (pending.isPromise) {
                            pending.reject(new Error(errorMessage));
                            return;
                        }
                        if (global.chrome && global.chrome.runtime) {
                            global.chrome.runtime.lastError = { message: errorMessage };
                        }
                        try {
                            pending.callback(undefined);
                        } catch (callbackError) {
                            console.error('Extension API callback failed (' + pending.apiName + '): ' + (callbackError.stack || callbackError));
                        } finally {
                            if (global.chrome && global.chrome.runtime) global.chrome.runtime.lastError = null;
                        }
                    }

                    function __serializeHostArgs(apiName, argsArray) {
                        var normalized = Array.isArray(argsArray) ? argsArray.slice() :
                            (argsArray !== undefined && argsArray !== null ? [argsArray] : []);
                        // JavaScript functions are omitted by JSON.stringify. Chrome's
                        // scripting.executeScript accepts a function and serializes its
                        // source for execution in the target document. Preserve that source
                        // explicitly across the Kotlin/JSON IPC boundary.
                        if (apiName === 'scripting.executeScript') {
                            for (var i = 0; i < normalized.length; i++) {
                                var injection = normalized[i];
                                if (!injection || typeof injection !== 'object') continue;
                                if (typeof injection.func === 'function') {
                                    var source = Function.prototype.toString.call(injection.func);
                                    if (!source || source.indexOf('[native code]') !== -1) {
                                        throw new TypeError('SCRIPTING_FUNCTION_NOT_SERIALIZABLE');
                                    }
                                    var copy = {};
                                    Object.keys(injection).forEach(function(key) {
                                        if (key !== 'func') copy[key] = injection[key];
                                    });
                                    copy.func = source;
                                    normalized[i] = copy;
                                }
                            }
                        }
                        if (apiName === 'action.setIcon' || apiName === 'browserAction.setIcon' || apiName === 'pageAction.setIcon') {
                            function __encodeImageData(img) {
                                if (!img || typeof img !== 'object') return img;
                                var w = Number(img.width || 0);
                                var h = Number(img.height || 0);
                                if (w > 0 && h > 0 && img.data && typeof img.data.length === 'number') {
                                    return {
                                        width: w,
                                        height: h,
                                        rgbaBase64: __uint8ToBase64(__toUint8(img.data))
                                    };
                                }
                                return img;
                            }
                            for (var si = 0; si < normalized.length; si++) {
                                var iconDetails = normalized[si];
                                if (!iconDetails || typeof iconDetails !== 'object' || !iconDetails.imageData) continue;
                                var nextDetails = {};
                                Object.keys(iconDetails).forEach(function(k) { nextDetails[k] = iconDetails[k]; });
                                var rawImgData = iconDetails.imageData;
                                if (rawImgData.width > 0 && rawImgData.height > 0 && rawImgData.data) {
                                    nextDetails.imageData = __encodeImageData(rawImgData);
                                } else if (typeof rawImgData === 'object') {
                                    var encodedMap = {};
                                    Object.keys(rawImgData).forEach(function(sz) {
                                        encodedMap[sz] = __encodeImageData(rawImgData[sz]);
                                    });
                                    nextDetails.imageData = encodedMap;
                                }
                                normalized[si] = nextDetails;
                            }
                        }
                        return normalized;
                    }

                    function __callHost(apiName, argsArray, callback, onRequestId) {
                        var reqId = 'v8_req_' + (__reqCounter++) + '_' + Date.now();
                        if (typeof onRequestId === 'function') {
                            try { onRequestId(reqId); } catch (_) {}
                        }
                        var isPromise = false;
                        var resolveFn = null;
                        var rejectFn = null;
                        var pending;

                        if (typeof callback === 'function') {
                            pending = {
                                callback: callback,
                                isPromise: false,
                                apiName: apiName,
                                payloadBytes: -1,
                                serializeMs: 0,
                                stage: 'init',
                                timeoutId: null
                            };
                        } else {
                            isPromise = true;
                            var p = new Promise(function(resolve, reject) {
                                resolveFn = resolve;
                                rejectFn = reject;
                            });
                            pending = {
                                resolve: resolveFn,
                                reject: rejectFn,
                                isPromise: true,
                                apiName: apiName,
                                payloadBytes: -1,
                                serializeMs: 0,
                                stage: 'init',
                                timeoutId: null
                            };
                        }
                        __pendingCalls[reqId] = pending;

                        try {
                            var serStart = Date.now();
                            pending.stage = 'serialize_args';
                            var normalizedArgs = __serializeHostArgs(apiName, argsArray);
                            pending.stage = 'json_stringify';
                            var preferFastJson = (typeof apiName === 'string') &&
                                (apiName.indexOf('indexeddb.') === 0 || apiName.indexOf('runtime.crypto.') === 0);
                            var payloadStr = __safeStringify({ args: normalizedArgs }, preferFastJson);
                            if (typeof payloadStr !== 'string') {
                                payloadStr = '{"args":[]}';
                            }
                            pending.serializeMs = Math.max(0, Date.now() - serStart);
                            pending.payloadBytes = payloadStr.length;
                            pending.stage = 'size_guard';
                            if (pending.payloadBytes > 64 * 1024 * 1024) {
                                throw new Error(
                                    'PAYLOAD_TOO_LARGE: ' + apiName + ' (requestId=' + reqId +
                                    ' bytes=' + pending.payloadBytes + ' maxBytes=67108864)'
                                );
                            }
                            if (pending.serializeMs >= 500) {
                                try {
                                    console.warn(
                                        '[HOST_SERIALIZE_SLOW] api=' + apiName + ' requestId=' + reqId +
                                        ' bytes=' + pending.payloadBytes + ' serMs=' + pending.serializeMs
                                    );
                                } catch (_) {}
                            }
                            if (typeof global.__orionNativeHostBridge !== 'function') {
                                throw new Error('NATIVE_HOST_BRIDGE_UNAVAILABLE');
                            }
                            pending.stage = 'timeout_arm';
                            // Arm the 35s host-wait watchdog AFTER synchronous serialization finishes so
                            // payloadBytes is never -1 and synchronous JS/Watchdog aborts never leave an
                            // orphaned 35s timer pointing to an unsubmitted host call.
                            pending.timeoutId = global.setTimeout(function() {
                                var detail = 'EXTENSION_API_REQUEST_TIMEOUT: ' + apiName +
                                    ' (requestId=' + reqId + ' bytes=' + pending.payloadBytes +
                                    ' serMs=' + pending.serializeMs + ' stage=' + pending.stage + ')';
                                __completeHostCallError(reqId, detail);
                                console.error(
                                    'Extension API request timed out: ' + apiName +
                                    ' requestId=' + reqId + ' bytes=' + pending.payloadBytes +
                                    ' serMs=' + pending.serializeMs + ' stage=' + pending.stage
                                );
                            }, 65000);
                            pending.stage = 'native_bridge';
                            global.__orionNativeHostBridge(apiName, reqId, payloadStr);
                            pending.stage = 'host_ipc';
                        } catch (e) {
                            var errText = e && (e.message || e.stack) ? (e.message || e.stack) : String(e);
                            var stageAtFail = pending.stage || 'unknown';
                            try {
                                console.error(
                                    '[HOST_CALL_PREP_ERROR] api=' + apiName + ' stage=' + stageAtFail +
                                    ' requestId=' + reqId + ' bytes=' + pending.payloadBytes +
                                    ' error=' + errText
                                );
                            } catch (_) {}
                            __completeHostCallError(reqId, errText);
                        }

                        if (isPromise) {
                            return p;
                        }
                    }

                    global.__orionResolveHostCall = function(reqId, resultJson, errorMsg) {
                        var pending = __pendingCalls[reqId];
                        if (!pending) return false;
                        delete __pendingCalls[reqId];
                        __clearHostCallTimeout(pending);

                        var parsed = undefined;
                        if (typeof resultJson === 'string') {
                            if (resultJson.length > 0) {
                                try { parsed = JSON.parse(resultJson); } catch (e) { parsed = resultJson; }
                            }
                        } else if (resultJson !== undefined) {
                            parsed = resultJson;
                        }

                        if (errorMsg) {
                            if (pending.isPromise) {
                                pending.reject(new Error(errorMsg));
                            } else {
                                if (global.chrome && global.chrome.runtime) {
                                    global.chrome.runtime.lastError = { message: errorMsg };
                                }
                                try {
                                    pending.callback(undefined);
                                } finally {
                                    if (global.chrome && global.chrome.runtime) {
                                        global.chrome.runtime.lastError = null;
                                    }
                                }
                            }
                        } else {
                            if (global.chrome && global.chrome.runtime) {
                                global.chrome.runtime.lastError = null;
                            }
                            if (pending.isPromise) {
                                pending.resolve(parsed);
                            } else {
                                pending.callback(parsed);
                            }
                        }
                        return true;
                    };

                    // 6. ExtendableEvent and waitUntil implementation
                    function ExtendableEvent(type) {
                        this.type = type;
                        var waitId = 'wait_' + (++__reqCounter) + '_' + Date.now();
                        this.waitUntil = function(promise) {
                            if (promise && typeof promise.then === 'function') {
                                __callHost('runtime.keepalive', ['startWaitUntil', waitId, 'waitUntil_' + type]);
                                promise.then(function() {
                                    __callHost('runtime.keepalive', ['endWaitUntil', waitId]);
                                }, function(err) {
                                    __callHost('runtime.keepalive', ['endWaitUntil', waitId]);
                                });
                            }
                        };
                    }
                    global.ExtendableEvent = ExtendableEvent;

                    var __workerListeners = {};
                    global.addEventListener = function(type, fn) {
                        if (typeof fn !== 'function') return;
                        __workerListeners[type] = __workerListeners[type] || [];
                        if (__workerListeners[type].indexOf(fn) === -1) {
                            __workerListeners[type].push(fn);
                        }
                    };
                    global.removeEventListener = function(type, fn) {
                        var list = __workerListeners[type];
                        if (!list) return;
                        var idx = list.indexOf(fn);
                        if (idx !== -1) list.splice(idx, 1);
                    };

                    global.onerror = null;
                    global.onunhandledrejection = null;
                    global.__orionOnUnhandledRejection = function(reason) {
                        var evt = {
                            type: 'unhandledrejection',
                            reason: reason,
                            defaultPrevented: false,
                            preventDefault: function() { this.defaultPrevented = true; }
                        };
                        if (typeof global.onunhandledrejection === 'function') {
                            try { global.onunhandledrejection(evt); } catch (e) { console.error(e); }
                        }
                        var list = __workerListeners['unhandledrejection'] || [];
                        for (var i = 0; i < list.length; i++) {
                            try { list[i](evt); } catch (e) { console.error(e); }
                        }
                    };

                    // 7. Chrome Event implementation
                    var __eventObjects = {};
                    function __createEvent(eventName, skipRegistry) {
                        if (eventName && !skipRegistry && __eventObjects[eventName]) return __eventObjects[eventName];
                        var listeners = [];
                        var registered = false;
                        var registerWithHost = function(filter, extraInfoSpec) {
                            if (eventName && !skipRegistry && (!registered || (eventName.indexOf('webRequest.') === 0 && (filter || extraInfoSpec)))) {
                                registered = true;
                                try {
                                    var regArgs = [eventName];
                                    if (filter !== undefined || extraInfoSpec !== undefined) {
                                        regArgs.push(filter || null);
                                        regArgs.push(extraInfoSpec || null);
                                    }
                                    __callHost('runtime.registerEventListener', regArgs);
                                }
                                catch (e) { registered = false; console.error('Failed to register event ' + eventName + ': ' + e); }
                            }
                        };
                        var unregisterFromHost = function() {
                            if (registered && eventName) {
                                registered = false;
                                try { __callHost('runtime.unregisterEventListener', [eventName]); }
                                catch (e) { console.error('Failed to unregister event ' + eventName + ': ' + e); }
                            }
                        };
                        var eventObject = {
                            addListener: function(fn, filter, extraInfoSpec) {
                                if (typeof fn === 'function' && listeners.indexOf(fn) === -1) {
                                    listeners.push(fn);
                                    registerWithHost(filter, extraInfoSpec);
                                }
                            },
                            removeListener: function(fn) {
                                var idx = listeners.indexOf(fn);
                                if (idx !== -1) listeners.splice(idx, 1);
                                if (listeners.length === 0) unregisterFromHost();
                            },
                            hasListener: function(fn) { return listeners.indexOf(fn) !== -1; },
                            hasListeners: function() { return listeners.length > 0; },
                            _getListeners: function() { return listeners.slice(); },
                            _dispatch: function() {
                                var args = Array.prototype.slice.call(arguments);
                                var asyncExpected = false;
                                var copy = listeners.slice();
                                for (var i = 0; i < copy.length; i++) {
                                    try {
                                        var res = copy[i].apply(null, args);
                                        if (res === true) {
                                            asyncExpected = true;
                                        } else if (res && typeof res.then === 'function') {
                                            asyncExpected = true;
                                            let eventKeepId = 'event_' + (++__reqCounter) + '_' + Date.now();
                                            __callHost('runtime.keepalive', ['startKeepalive', eventKeepId, 'EVENT_PROMISE:' + (eventName || 'unknown')]);
                                            Promise.resolve(res).then(function() {
                                                __callHost('runtime.keepalive', ['endKeepalive', eventKeepId]);
                                            }, function() {
                                                __callHost('runtime.keepalive', ['endKeepalive', eventKeepId]);
                                            });
                                        }
                                    } catch (e) {
                                        var __argTypes = '';
                                        try {
                                            __argTypes = args.map(function(a) {
                                                return a === undefined ? 'undefined' : (a === null ? 'null' : (Array.isArray(a) ? 'array' : typeof a));
                                            }).join(',');
                                        } catch (_) {}
                                        console.error('Event listener error [' + (eventName || 'unknown') + '] args=(' + __argTypes + '): ' + (e && (e.stack || e.message) ? (e.stack || e.message) : e));
                                    }
                                }
                                return asyncExpected;
                            }
                        };
                        if (eventName && !skipRegistry) __eventObjects[eventName] = eventObject;
                        return eventObject;
                    }

                    // 8. Port implementation
                    var __activePorts = {};
                    function Port(channelId, name, sender) {
                        this.channelId = channelId;
                        this.name = name || '';
                        if (sender !== undefined && sender !== null) {
                            this.sender = sender;
                        }
                        this.onMessage = __createEvent('port.onMessage', true);
                        this.onDisconnect = __createEvent('port.onDisconnect', true);
                        var self = this;
                        this.postMessage = function(msg) {
                            __callHost('runtime.portPostMessage', [channelId, msg]);
                        };
                        this.disconnect = function() {
                            delete __activePorts[channelId];
                            __callHost('runtime.portDisconnect', [channelId]);
                        };
                    }

                    // 9. Chrome / Browser API surface
                    var extId = '${extensionId}';
                    var __manifestJson = ${manifestLiteral};
                    var __grantedPermsRaw = ${grantedPermsLiteral};
                    var __hasDnrPermission = (function() {
                        var dnrNames = {
                            declarativenetrequest: true,
                            declarativenetrequestwithhostaccess: true,
                            declarativenetrequestfeedback: true
                        };
                        try {
                            if (typeof __grantedPermsRaw === 'string') {
                                var gp = JSON.parse(__grantedPermsRaw || '[]');
                                if (Array.isArray(gp)) {
                                    for (var gi = 0; gi < gp.length; gi++) {
                                        if (dnrNames[String(gp[gi] || '').toLowerCase().trim()]) return true;
                                    }
                                    return false;
                                }
                            }
                            var mf = JSON.parse(__manifestJson || '{}') || {};
                            if (Array.isArray(mf.permissions)) {
                                for (var mi = 0; mi < mf.permissions.length; mi++) {
                                    if (dnrNames[String(mf.permissions[mi] || '').toLowerCase().trim()]) return true;
                                }
                                return false;
                            }
                            if (Array.isArray(mf.optional_permissions)) {
                                return false;
                            }
                        } catch (_) {}
                        return true;
                    })();
                    var __i18nMessages = {};
                    try { __i18nMessages = JSON.parse(${messagesLiteral} || '{}') || {}; } catch (_) { __i18nMessages = {}; }
                    var __dnrApiObj = {
                        DYNAMIC_RULESET_ID: '_dynamic',
                        SESSION_RULESET_ID: '_session',
                        GUARANTEED_MINIMUM_STATIC_RULES: 30000,
                        MAX_NUMBER_OF_DYNAMIC_RULES: 5000,
                        MAX_NUMBER_OF_SESSION_RULES: 5000,
                        MAX_NUMBER_OF_DYNAMIC_AND_SESSION_RULES: 5000,
                        MAX_NUMBER_OF_REGEX_RULES: 1000,
                        MAX_NUMBER_OF_ENABLED_STATIC_RULESETS: 50,
                        MAX_NUMBER_OF_STATIC_RULESETS: 100,
                        RuleActionType: {
                            BLOCK: 'block',
                            REDIRECT: 'redirect',
                            ALLOW: 'allow',
                            UPGRADE_SCHEME: 'upgradeScheme',
                            MODIFY_HEADERS: 'modifyHeaders',
                            ALLOW_ALL_REQUESTS: 'allowAllRequests'
                        },
                        ResourceType: {
                            MAIN_FRAME: 'main_frame',
                            SUB_FRAME: 'sub_frame',
                            STYLESHEET: 'stylesheet',
                            SCRIPT: 'script',
                            IMAGE: 'image',
                            FONT: 'font',
                            OBJECT: 'object',
                            XMLHTTPREQUEST: 'xmlhttprequest',
                            PING: 'ping',
                            CSP_REPORT: 'csp_report',
                            MEDIA: 'media',
                            WEBSOCKET: 'websocket',
                            WEBTRANSPORT: 'webtransport',
                            WEBBUNDLE: 'webbundle',
                            OTHER: 'other'
                        },
                        DomainType: {
                            FIRST_PARTY: 'firstParty',
                            THIRD_PARTY: 'thirdParty'
                        },
                        HeaderOperation: {
                            APPEND: 'append',
                            SET: 'set',
                            REMOVE: 'remove'
                        },
                        RequestMethod: {
                            CONNECT: 'connect',
                            DELETE: 'delete',
                            GET: 'get',
                            HEAD: 'head',
                            OPTIONS: 'options',
                            OTHER: 'other',
                            PATCH: 'patch',
                            POST: 'post',
                            PUT: 'put'
                        },
                        updateDynamicRules: function(options, cb) { return __callHost('declarativeNetRequest.updateDynamicRules', [options || {}], cb); },
                        getDynamicRules: function(options, cb) {
                            if (typeof options === 'function') { cb = options; options = {}; }
                            return __callHost('declarativeNetRequest.getDynamicRules', [options || {}], cb);
                        },
                        updateSessionRules: function(options, cb) { return __callHost('declarativeNetRequest.updateSessionRules', [options || {}], cb); },
                        getSessionRules: function(options, cb) {
                            if (typeof options === 'function') { cb = options; options = {}; }
                            return __callHost('declarativeNetRequest.getSessionRules', [options || {}], cb);
                        },
                        getMatchedRules: function(filter, cb) {
                            if (typeof filter === 'function') { cb = filter; filter = {}; }
                            return __callHost('declarativeNetRequest.getMatchedRules', [filter || {}], cb);
                        },
                        isRegexSupported: function(details, cb) { return __callHost('declarativeNetRequest.isRegexSupported', [details || {}], cb); },
                        setExtensionActionOptions: function(details, cb) { return __callHost('declarativeNetRequest.setExtensionActionOptions', [details || {}], cb); },
                        getEnabledRulesets: function(cb) { return __callHost('declarativeNetRequest.getEnabledRulesets', [], cb); },
                        updateEnabledRulesets: function(options, cb) { return __callHost('declarativeNetRequest.updateEnabledRulesets', [options || {}], cb); },
                        updateStaticRules: function(options, cb) { return __callHost('declarativeNetRequest.updateStaticRules', [options || {}], cb); },
                        getDisabledRuleIds: function(options, cb) { return __callHost('declarativeNetRequest.getDisabledRuleIds', [options || {}], cb); },
                        getAvailableStaticRuleCount: function(cb) { return __callHost('declarativeNetRequest.getAvailableStaticRuleCount', [], cb); },
                        testMatchOutcome: function(options, cb) { return __callHost('declarativeNetRequest.testMatchOutcome', [options || {}], cb); },
                        onRuleMatchedDebug: __createEvent('declarativeNetRequest.onRuleMatchedDebug')
                    };
                    global.chrome = {
                        runtime: {
                            id: extId,
                            lastError: null,
                            getURL: function(path) {
                                return 'chrome-extension://' + extId + '/' + (path ? String(path).replace(/^\/+/, '') : '');
                            },
                            getManifest: function() {
                                try {
                                    var m = JSON.parse(__manifestJson);
                                    var expand = function(val) {
                                        if (typeof val === 'string') {
                                            if (val.indexOf('__MSG_') === -1) return val;
                                            return val.replace(/__MSG_([A-Za-z0-9_@]+)__/g, function(full, key) {
                                                var resolved = (global.chrome && global.chrome.i18n && typeof global.chrome.i18n.getMessage === 'function')
                                                    ? global.chrome.i18n.getMessage(key) : '';
                                                return resolved || full;
                                            });
                                        }
                                        if (Array.isArray(val)) return val.map(expand);
                                        if (val && typeof val === 'object') {
                                            var out = {};
                                            Object.keys(val).forEach(function(k) { out[k] = expand(val[k]); });
                                            return out;
                                        }
                                        return val;
                                    };
                                    return expand(m);
                                } catch (e) { return {}; }
                            },
                            getVersion: function() {
                                try { var m = JSON.parse(__manifestJson); return m.version || ''; } catch (e) { return ''; }
                            },
                            ContextType: {
                                TAB: 'TAB',
                                POPUP: 'POPUP',
                                BACKGROUND: 'BACKGROUND',
                                OFFSCREEN_DOCUMENT: 'OFFSCREEN_DOCUMENT',
                                SIDE_PANEL: 'SIDE_PANEL',
                                DEVELOPER_TOOLS: 'DEVELOPER_TOOLS'
                            },
                            OnInstalledReason: {
                                INSTALL: 'install',
                                UPDATE: 'update',
                                CHROME_UPDATE: 'chrome_update',
                                SHARED_MODULE_UPDATE: 'shared_module_update'
                            },
                            PlatformOs: {
                                MAC: 'mac',
                                WIN: 'win',
                                ANDROID: 'android',
                                CROS: 'cros',
                                LINUX: 'linux',
                                OPENBSD: 'openbsd'
                            },
                            PlatformArch: {
                                ARM: 'arm',
                                ARM64: 'arm64',
                                X86_32: 'x86-32',
                                X86_64: 'x86-64',
                                MIPS: 'mips',
                                MIPS64: 'mips64'
                            },
                            getPlatformInfo: function(cb) { return __callHost('runtime.getPlatformInfo', [], cb); },
                            openOptionsPage: function(cb) { return __callHost('runtime.openOptionsPage', [], cb); },
                            setUninstallURL: function(url, cb) { return __callHost('runtime.setUninstallURL', [url], cb); },
                            getContexts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('runtime.getContexts', [filter || {}], cb);
                            },
                            reload: function() { return __callHost('runtime.reload', []); },

                            sendMessage: function(arg1, arg2, arg3, arg4) {
                                var targetId = extId;
                                var message = arg1;
                                var options = {};
                                var cb = null;
                                if (typeof arg1 === 'string' && arguments.length > 1 && typeof arg2 !== 'function') {
                                    targetId = arg1;
                                    message = arg2;
                                    if (typeof arg3 === 'function') {
                                        cb = arg3;
                                    } else if (typeof arg3 === 'object' && arg3 !== null) {
                                        options = arg3;
                                        if (typeof arg4 === 'function') cb = arg4;
                                    }
                                } else {
                                    if (typeof arg2 === 'function') {
                                        cb = arg2;
                                    } else if (typeof arg2 === 'object' && arg2 !== null) {
                                        options = arg2;
                                        if (typeof arg3 === 'function') cb = arg3;
                                    }
                                }
                                return __callHost('runtime.sendMessage', [targetId, message, options], cb);
                            },
                            connect: function(arg1, arg2) {
                                var targetId = extId;
                                var name = '';
                                if (typeof arg1 === 'string') {
                                    targetId = arg1;
                                    if (arg2 && arg2.name) name = arg2.name;
                                } else if (arg1 && typeof arg1 === 'object') {
                                    if (arg1.name) name = arg1.name;
                                }
                                var channelId = 'channel_' + (++__reqCounter) + '_' + Date.now();
                                var port = new Port(channelId, name, undefined);
                                __activePorts[channelId] = port;
                                __callHost('runtime.portConnect', [targetId, channelId, name]);
                                return port;
                            },
                            onMessage: __createEvent('runtime.onMessage'),
                            onConnect: __createEvent('runtime.onConnect'),
                            onInstalled: __createEvent('runtime.onInstalled'),
                            onStartup: __createEvent('runtime.onStartup'),
                            onSuspend: __createEvent('runtime.onSuspend'),
                            onSuspendCanceled: __createEvent('runtime.onSuspendCanceled'),
                            onMessageExternal: __createEvent('runtime.onMessageExternal'),
                            onConnectExternal: __createEvent('runtime.onConnectExternal'),
                            onConnectNative: __createEvent('runtime.onConnectNative'),
                            onUpdateAvailable: __createEvent('runtime.onUpdateAvailable'),
                            onRestartRequired: __createEvent('runtime.onRestartRequired'),
                            onBrowserUpdateAvailable: __createEvent('runtime.onBrowserUpdateAvailable'),
                            onUserScriptConnect: __createEvent('runtime.onUserScriptConnect'),
                            onUserScriptMessage: __createEvent('runtime.onUserScriptMessage')
                        },
                        storage: {
                            local: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.local.get', ['local', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.local.set', ['local', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.local.remove', ['local', keys], cb); },
                                clear: function(cb) { return __callHost('storage.local.clear', ['local'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.local.getBytesInUse', ['local', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.local.getKeys', ['local'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.local.setAccessLevel', ['local', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.local.getAccessLevel', ['local'], cb); },
                                onChanged: __createEvent('storage.local.onChanged')
                            },
                            sync: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.sync.get', ['sync', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.sync.set', ['sync', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.sync.remove', ['sync', keys], cb); },
                                clear: function(cb) { return __callHost('storage.sync.clear', ['sync'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.sync.getBytesInUse', ['sync', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.sync.getKeys', ['sync'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.sync.setAccessLevel', ['sync', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.sync.getAccessLevel', ['sync'], cb); },
                                onChanged: __createEvent('storage.sync.onChanged')
                            },
                            session: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.session.get', ['session', keys === undefined ? null : keys], cb);
                                },
                                set: function(items, cb) { return __callHost('storage.session.set', ['session', items], cb); },
                                remove: function(keys, cb) { return __callHost('storage.session.remove', ['session', keys], cb); },
                                clear: function(cb) { return __callHost('storage.session.clear', ['session'], cb); },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.session.getBytesInUse', ['session', keys === undefined ? null : keys], cb);
                                },
                                getKeys: function(cb) { return __callHost('storage.session.getKeys', ['session'], cb); },
                                setAccessLevel: function(details, cb) { return __callHost('storage.session.setAccessLevel', ['session', details && details.accessLevel ? details.accessLevel : 'TRUSTED_AND_UNTRUSTED_CONTEXTS'], cb); },
                                getAccessLevel: function(cb) { return __callHost('storage.session.getAccessLevel', ['session'], cb); },
                                onChanged: __createEvent('storage.session.onChanged')
                            },
                            managed: {
                                get: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.managed.get', ['managed', keys === undefined ? null : keys], cb);
                                },
                                getBytesInUse: function(keys, cb) {
                                    if (typeof keys === 'function') { cb = keys; keys = null; }
                                    return __callHost('storage.managed.getBytesInUse', ['managed', keys === undefined ? null : keys], cb);
                                },
                                onChanged: __createEvent('storage.managed.onChanged')
                            },
                            onChanged: __createEvent('storage.onChanged')
                        },
                        tabs: {
                            query: function(queryInfo, cb) {
                                if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
                                return __callHost('tabs.query', [queryInfo || {}], cb);
                            },
                            get: function(tabId, cb) { return __callHost('tabs.get', [tabId], cb); },
                            sendMessage: function(tabId, message, optionsOrCallback, responseCallback) {
                                var opts = {};
                                var cb = null;
                                if (typeof optionsOrCallback === 'function') {
                                    cb = optionsOrCallback;
                                } else if (typeof optionsOrCallback === 'object' && optionsOrCallback !== null) {
                                    opts = optionsOrCallback;
                                    if (typeof responseCallback === 'function') cb = responseCallback;
                                }
                                return __callHost('tabs.sendMessage', [tabId, message, opts], cb);
                            },
                            connect: function(tabId, connectInfo) {
                                var name = (connectInfo && connectInfo.name) ? connectInfo.name : '';
                                var channelId = 'tab_channel_' + (++__reqCounter) + '_' + Date.now();
                                var port = new Port(channelId, name, undefined);
                                __activePorts[channelId] = port;
                                var infoPayload = {
                                    name: name,
                                    frameId: (connectInfo && connectInfo.frameId !== undefined) ? connectInfo.frameId : -1,
                                    channelId: channelId
                                };
                                __callHost('tabs.connect', [tabId, infoPayload]);
                                return port;
                            },
                            create: function(createProperties, cb) { return __callHost('tabs.create', [createProperties || {}], cb); },
                            update: function(tabId, updateProperties, cb) {
                                if (typeof tabId === 'object' && tabId !== null) {
                                    cb = updateProperties;
                                    updateProperties = tabId;
                                    tabId = null;
                                }
                                return __callHost('tabs.update', [tabId, updateProperties || {}], cb);
                            },
                            reload: function(tabId, reloadProperties, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; reloadProperties = {}; }
                                else if (typeof reloadProperties === 'function') { cb = reloadProperties; reloadProperties = {}; }
                                return __callHost('tabs.reload', [tabId, reloadProperties || {}], cb);
                            },
                            remove: function(tabIds, cb) { return __callHost('tabs.remove', [tabIds], cb); },
                            onUpdated: __createEvent('tabs.onUpdated'),
                            onCreated: __createEvent('tabs.onCreated'),
                            onRemoved: __createEvent('tabs.onRemoved'),
                            onActivated: __createEvent('tabs.onActivated'),
                            onAttached: __createEvent('tabs.onAttached'),
                            onDetached: __createEvent('tabs.onDetached'),
                            onHighlighted: __createEvent('tabs.onHighlighted'),
                            onMoved: __createEvent('tabs.onMoved'),
                            onReplaced: __createEvent('tabs.onReplaced'),
                            onZoomChange: __createEvent('tabs.onZoomChange')
                        },
                        alarms: {
                            create: function(nameOrInfo, alarmInfo, cb) {
                                var name = '';
                                var info = {};
                                var callback = cb;
                                if (typeof nameOrInfo === 'string') {
                                    name = nameOrInfo;
                                    if (typeof alarmInfo === 'function') {
                                        callback = alarmInfo;
                                    } else {
                                        info = alarmInfo || {};
                                    }
                                } else if (typeof nameOrInfo === 'object' && nameOrInfo !== null) {
                                    info = nameOrInfo;
                                    if (typeof alarmInfo === 'function') {
                                        callback = alarmInfo;
                                    }
                                }
                                return __callHost('alarms.create', [name, info], callback);
                            },
                            get: function(name, cb) {
                                if (typeof name === 'function') { cb = name; name = ''; }
                                return __callHost('alarms.get', [name || ''], cb);
                            },
                            getAll: function(cb) { return __callHost('alarms.getAll', [], cb); },
                            clear: function(name, cb) {
                                if (typeof name === 'function') { cb = name; name = ''; }
                                return __callHost('alarms.clear', [name || ''], cb);
                            },
                            clearAll: function(cb) { return __callHost('alarms.clearAll', [], cb); },
                            onAlarm: __createEvent('alarms.onAlarm')
                        },
                        action: {
                            setIcon: function(details, cb) { return __callHost('action.setIcon', [details], cb); },
                            setTitle: function(details, cb) { return __callHost('action.setTitle', [details], cb); },
                            setBadgeText: function(details, cb) { return __callHost('action.setBadgeText', [details], cb); },
                            setBadgeBackgroundColor: function(details, cb) { return __callHost('action.setBadgeBackgroundColor', [details], cb); },
                            setBadgeTextColor: function(details, cb) { return __callHost('action.setBadgeTextColor', [details], cb); },
                            setPopup: function(details, cb) { return __callHost('action.setPopup', [details], cb); },
                            getPopup: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getPopup', [details || {}], cb);
                            },
                            getBadgeText: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getBadgeText', [details || {}], cb);
                            },
                            getBadgeBackgroundColor: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getBadgeBackgroundColor', [details || {}], cb);
                            },
                            getTitle: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.getTitle', [details || {}], cb);
                            },
                            enable: function(tabId, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; }
                                var details = (tabId && typeof tabId === 'object') ? tabId : (tabId !== null && tabId !== undefined ? { tabId: tabId } : {});
                                return __callHost('action.enable', [details], cb);
                            },
                            disable: function(tabId, cb) {
                                if (typeof tabId === 'function') { cb = tabId; tabId = null; }
                                var details = (tabId && typeof tabId === 'object') ? tabId : (tabId !== null && tabId !== undefined ? { tabId: tabId } : {});
                                return __callHost('action.disable', [details], cb);
                            },
                            isEnabled: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('action.isEnabled', [details || {}], cb);
                            },
                            getUserSettings: function(cb) {
                                return __callHost('action.getUserSettings', [], cb);
                            },
                            openPopup: function(options, cb) {
                                if (typeof options === 'function') { cb = options; options = {}; }
                                return __callHost('action.openPopup', [options || {}], cb);
                            },
                            onClicked: __createEvent('action.onClicked')
                        },
                        cookies: {
                            get: function(details, cb) { return __callHost('cookies.get', [details], cb); },
                            getAll: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('cookies.getAll', [details || {}], cb);
                            },
                            set: function(details, cb) { return __callHost('cookies.set', [details], cb); },
                            remove: function(details, cb) { return __callHost('cookies.remove', [details], cb); },
                            onChanged: __createEvent('cookies.onChanged')
                        },
                        scripting: {
                            ExecutionWorld: {
                                ISOLATED: 'ISOLATED',
                                MAIN: 'MAIN'
                            },
                            StyleOrigin: {
                                AUTHOR: 'AUTHOR',
                                USER: 'USER'
                            },
                            executeScript: function(injection, cb) { return __callHost('scripting.executeScript', [injection], cb); },
                            insertCSS: function(injection, cb) { return __callHost('scripting.insertCSS', [injection], cb); },
                            removeCSS: function(injection, cb) { return __callHost('scripting.removeCSS', [injection], cb); },
                            registerContentScripts: function(scripts, cb) { return __callHost('scripting.registerContentScripts', [scripts], cb); },
                            unregisterContentScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('scripting.unregisterContentScripts', [filter || {}], cb);
                            },
                            updateContentScripts: function(scripts, cb) { return __callHost('scripting.updateContentScripts', [scripts], cb); },
                            getRegisteredContentScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('scripting.getRegisteredContentScripts', [filter || {}], cb);
                            }
                        },
                        userScripts: {
                            register: function(scripts, cb) { return __callHost('userScripts.register', [scripts || []], cb); },
                            unregister: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('userScripts.unregister', [filter || {}], cb);
                            },
                            update: function(scripts, cb) { return __callHost('userScripts.update', [scripts || []], cb); },
                            getScripts: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('userScripts.getScripts', [filter || {}], cb);
                            },
                            configureWorld: function(properties, cb) { return __callHost('userScripts.configureWorld', [properties || {}], cb); },
                            getWorldConfigurations: function(cb) { return __callHost('userScripts.getWorldConfigurations', [], cb); },
                            resetWorldConfiguration: function(worldId, cb) {
                                if (typeof worldId === 'function') { cb = worldId; worldId = null; }
                                return __callHost('userScripts.resetWorldConfiguration', worldId ? [worldId] : [], cb);
                            }
                        },
                        permissions: {
                            contains: function(permissions, cb) { return __callHost('permissions.contains', [permissions], cb); },
                            request: function(permissions, cb) {
                                var pList = (permissions && Array.isArray(permissions.permissions)) ? permissions.permissions : [];
                                var requestsDnr = pList.some(function(p) {
                                    var lower = String(p || '').toLowerCase().trim();
                                    return lower === 'declarativenetrequest' || lower === 'declarativenetrequestwithhostaccess' || lower === 'declarativenetrequestfeedback';
                                });
                                if (typeof cb === 'function') {
                                    return __callHost('permissions.request', [permissions], function(granted) {
                                        if (granted && requestsDnr && global.chrome && !global.chrome.declarativeNetRequest) {
                                            global.chrome.declarativeNetRequest = __dnrApiObj;
                                        }
                                        cb(granted);
                                    });
                                }
                                return __callHost('permissions.request', [permissions]).then(function(granted) {
                                    if (granted && requestsDnr && global.chrome && !global.chrome.declarativeNetRequest) {
                                        global.chrome.declarativeNetRequest = __dnrApiObj;
                                    }
                                    return granted;
                                });
                            },
                            remove: function(permissions, cb) { return __callHost('permissions.remove', [permissions], cb); },
                            getAll: function(cb) { return __callHost('permissions.getAll', [], cb); },
                            onAdded: __createEvent('permissions.onAdded'),
                            onRemoved: __createEvent('permissions.onRemoved')
                        },
                        contextMenus: {
                            create: function(props, cb) {
                                var createProps = props || {};
                                var p = __callHost('contextMenus.create', [createProps], cb);
                                if (typeof cb !== 'function' && p && typeof p.catch === 'function') {
                                    p.catch(function() {});
                                }
                                return createProps.id !== undefined ? createProps.id : ('item_' + Date.now() + '_' + Math.random().toString(36).slice(2, 7));
                            },
                            update: function(id, props, cb) { return __callHost('contextMenus.update', [id, props], cb); },
                            remove: function(id, cb) { return __callHost('contextMenus.remove', [id], cb); },
                            removeAll: function(cb) { return __callHost('contextMenus.removeAll', [], cb); },
                            onClicked: __createEvent('contextMenus.onClicked')
                        },
                        bookmarks: {
                            get: function(ids, cb) { return __callHost('bookmarks.get', [ids], cb); },
                            getChildren: function(id, cb) { return __callHost('bookmarks.getChildren', [id], cb); },
                            getRecent: function(numberOfItems, cb) { return __callHost('bookmarks.getRecent', [numberOfItems], cb); },
                            getTree: function(cb) { return __callHost('bookmarks.getTree', [], cb); },
                            getSubTree: function(id, cb) { return __callHost('bookmarks.getSubTree', [id], cb); },
                            search: function(query, cb) { return __callHost('bookmarks.search', [query], cb); },
                            create: function(details, cb) { return __callHost('bookmarks.create', [details], cb); },
                            update: function(id, changes, cb) { return __callHost('bookmarks.update', [id, changes], cb); },
                            move: function(id, destination, cb) { return __callHost('bookmarks.move', [id, destination], cb); },
                            remove: function(id, cb) { return __callHost('bookmarks.remove', [id], cb); },
                            removeTree: function(id, cb) { return __callHost('bookmarks.removeTree', [id], cb); },
                            onCreated: __createEvent('bookmarks.onCreated'),
                            onRemoved: __createEvent('bookmarks.onRemoved'),
                            onChanged: __createEvent('bookmarks.onChanged'),
                            onMoved: __createEvent('bookmarks.onMoved'),
                            onChildrenReordered: __createEvent('bookmarks.onChildrenReordered'),
                            onImportBegan: __createEvent('bookmarks.onImportBegan'),
                            onImportEnded: __createEvent('bookmarks.onImportEnded')
                        },
                        history: {
                            search: function(details, cb) { return __callHost('history.search', [details || {}], cb); },
                            getVisits: function(details, cb) { return __callHost('history.getVisits', [details || {}], cb); },
                            addUrl: function(details, cb) { return __callHost('history.addUrl', [details || {}], cb); },
                            deleteUrl: function(details, cb) { return __callHost('history.deleteUrl', [details || {}], cb); },
                            deleteRange: function(range, cb) { return __callHost('history.deleteRange', [range || {}], cb); },
                            deleteAll: function(cb) { return __callHost('history.deleteAll', [], cb); },
                            onVisited: __createEvent('history.onVisited'),
                            onVisitRemoved: __createEvent('history.onVisitRemoved')
                        },
                        downloads: {
                            download: function(options, cb) { return __callHost('downloads.download', [options || {}], cb); },
                            search: function(query, cb) { return __callHost('downloads.search', [query || {}], cb); },
                            pause: function(id, cb) { return __callHost('downloads.pause', [id], cb); },
                            resume: function(id, cb) { return __callHost('downloads.resume', [id], cb); },
                            cancel: function(id, cb) { return __callHost('downloads.cancel', [id], cb); },
                            removeFile: function(id, cb) { return __callHost('downloads.removeFile', [id], cb); },
                            erase: function(query, cb) { return __callHost('downloads.erase', [query || {}], cb); },
                            open: function(id, cb) { return __callHost('downloads.open', [id], cb); },
                            onCreated: __createEvent('downloads.onCreated'),
                            onChanged: __createEvent('downloads.onChanged'),
                            onDeterminingFilename: __createEvent('downloads.onDeterminingFilename'),
                            onErased: __createEvent('downloads.onErased')
                        },
                        windows: {
                            WINDOW_ID_NONE: -1,
                            WINDOW_ID_CURRENT: -2,
                            get: function(windowId, getInfo, cb) {
                                if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
                                return __callHost('windows.get', [windowId, getInfo || {}], cb);
                            },
                            getCurrent: function(populate, cb) {
                                if (typeof populate === 'function') { cb = populate; populate = {}; }
                                return __callHost('windows.getCurrent', [populate || {}], cb);
                            },
                            getLastFocused: function(populate, cb) {
                                if (typeof populate === 'function') { cb = populate; populate = {}; }
                                return __callHost('windows.getLastFocused', [populate || {}], cb);
                            },
                            getAll: function(getInfo, cb) {
                                if (typeof getInfo === 'function') { cb = getInfo; getInfo = {}; }
                                return __callHost('windows.getAll', [getInfo || {}], cb);
                            },
                            update: function(windowId, updateInfo, cb) { return __callHost('windows.update', [windowId, updateInfo || {}], cb); },
                            remove: function(windowId, cb) { return __callHost('windows.remove', [windowId], cb); },
                            onCreated: __createEvent('windows.onCreated'),
                            onRemoved: __createEvent('windows.onRemoved'),
                            onFocusChanged: __createEvent('windows.onFocusChanged'),
                            onBoundsChanged: __createEvent('windows.onBoundsChanged')
                        },
                        tabGroups: {
                            query: function(queryInfo, cb) {
                                if (typeof queryInfo === 'function') { cb = queryInfo; queryInfo = {}; }
                                return __callHost('tabGroups.query', [queryInfo || {}], cb);
                            },
                            get: function(groupId, cb) { return __callHost('tabGroups.get', [groupId], cb); },
                            update: function(groupId, updateInfo, cb) { return __callHost('tabGroups.update', [groupId, updateInfo || {}], cb); },
                            move: function(groupId, moveInfo, cb) { return __callHost('tabGroups.move', [groupId, moveInfo || {}], cb); },
                            onCreated: __createEvent('tabGroups.onCreated'),
                            onMoved: __createEvent('tabGroups.onMoved'),
                            onRemoved: __createEvent('tabGroups.onRemoved'),
                            onUpdated: __createEvent('tabGroups.onUpdated')
                        },
                        sessions: {
                            restore: function(sessionId, cb) { return __callHost('sessions.restore', [sessionId], cb); },
                            getDevices: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('sessions.getDevices', [filter || {}], cb);
                            },
                            getRecentlyClosed: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('sessions.getRecentlyClosed', [filter || {}], cb);
                            },
                            onChanged: __createEvent('sessions.onChanged')
                        },
                        i18n: {
                            getUILanguage: function() { return 'en-US'; },
                            getMessage: function(messageName, substitutions) {
                                var name = String(messageName || '');
                                if (name === '@@extension_id') return extId;
                                if (name === '@@ui_locale') return 'en_US';
                                if (name === '@@bidi_dir') return 'ltr';
                                if (name === '@@bidi_reversed_dir') return 'rtl';
                                if (name === '@@bidi_start_edge') return 'left';
                                if (name === '@@bidi_end_edge') return 'right';
                                var entry = __i18nMessages && (Object.prototype.hasOwnProperty.call(__i18nMessages, name) ? __i18nMessages[name] : null);
                                if (!entry) {
                                    var lowerName = name.toLowerCase();
                                    for (var mk in __i18nMessages) {
                                        if (Object.prototype.hasOwnProperty.call(__i18nMessages, mk) && mk.toLowerCase() === lowerName) {
                                            entry = __i18nMessages[mk];
                                            break;
                                        }
                                    }
                                }
                                if (!entry || entry.message === undefined) return '';
                                var msg = String(entry.message);
                                var subs = Array.isArray(substitutions) ? substitutions : (substitutions !== undefined && substitutions !== null ? [substitutions] : []);
                                var placeholders = entry.placeholders || {};
                                var dollar = String.fromCharCode(36);
                                var namedRx = new RegExp('\\x24([A-Za-z0-9_@]+)\\x24', 'g');
                                msg = msg.replace(namedRx, function(m, key) {
                                    var phKey = String(key).toLowerCase();
                                    var ph = null;
                                    for (var pk in placeholders) {
                                        if (Object.prototype.hasOwnProperty.call(placeholders, pk) && pk.toLowerCase() === phKey) {
                                            ph = placeholders[pk];
                                            break;
                                        }
                                    }
                                    if (!ph || ph.content === undefined) return m;
                                    return String(ph.content).replace(new RegExp('\\x24([1-9])', 'g'), function(_, idx) {
                                        var pos = Number(idx) - 1;
                                        return subs[pos] !== undefined ? String(subs[pos]) : '';
                                    });
                                });
                                msg = msg.replace(new RegExp('\\x24\\x24', 'g'), dollar);
                                msg = msg.replace(new RegExp('\\x24([1-9])', 'g'), function(_, idx) {
                                    var pos = Number(idx) - 1;
                                    return subs[pos] !== undefined ? String(subs[pos]) : '';
                                });
                                return msg;
                            },
                            getAcceptLanguages: function(cb) {
                                return __callHost('i18n.getAcceptLanguages', [], cb);
                            },
                            detectLanguage: function(text, cb) {
                                return __callHost('i18n.detectLanguage', [String(text || '')], cb);
                            }
                        },
                        webNavigation: {
                            getFrame: function(details, cb) { return __callHost('webNavigation.getFrame', [details || {}], cb); },
                            getAllFrames: function(details, cb) { return __callHost('webNavigation.getAllFrames', [details || {}], cb); },
                            onBeforeNavigate: __createEvent('webNavigation.onBeforeNavigate'),
                            onCommitted: __createEvent('webNavigation.onCommitted'),
                            onDOMContentLoaded: __createEvent('webNavigation.onDOMContentLoaded'),
                            onCompleted: __createEvent('webNavigation.onCompleted'),
                            onErrorOccurred: __createEvent('webNavigation.onErrorOccurred'),
                            onHistoryStateUpdated: __createEvent('webNavigation.onHistoryStateUpdated'),
                            onReferenceFragmentUpdated: __createEvent('webNavigation.onReferenceFragmentUpdated'),
                            onCreatedNavigationTarget: __createEvent('webNavigation.onCreatedNavigationTarget'),
                            onTabReplaced: __createEvent('webNavigation.onTabReplaced')
                        },
                        offscreen: {
                            Reason: {
                                TESTING: 'TESTING',
                                AUDIO_PLAYBACK: 'AUDIO_PLAYBACK',
                                IFRAME_SCRIPTING: 'IFRAME_SCRIPTING',
                                DOM_SCRAPING: 'DOM_SCRAPING',
                                BLOBS: 'BLOBS',
                                DOM_PARSER: 'DOM_PARSER',
                                USER_MEDIA: 'USER_MEDIA',
                                DISPLAY_MEDIA: 'DISPLAY_MEDIA',
                                WEB_RTC: 'WEB_RTC',
                                CLIPBOARD: 'CLIPBOARD',
                                LOCAL_STORAGE: 'LOCAL_STORAGE',
                                WORKERS: 'WORKERS',
                                BATTERY_STATUS: 'BATTERY_STATUS',
                                MATCH_MEDIA: 'MATCH_MEDIA',
                                GEOLOCATION: 'GEOLOCATION'
                            },
                            createDocument: function(params, cb) { return __callHost('offscreen.createDocument', [params || {}], cb); },
                            closeDocument: function(cb) { return __callHost('offscreen.closeDocument', [], cb); },
                            hasDocument: function(cb) { return __callHost('offscreen.hasDocument', [], cb); }
                        },
                        management: {
                            get: function(id, cb) { return __callHost('management.get', [id], cb); },
                            getSelf: function(cb) { return __callHost('management.getSelf', [], cb); },
                            getAll: function(cb) { return __callHost('management.getAll', [], cb); },
                            setEnabled: function(id, enabled, cb) { return __callHost('management.setEnabled', [id, enabled], cb); },
                            uninstall: function(id, options, cb) { return __callHost('management.uninstall', [id, options || {}], cb); },
                            uninstallSelf: function(options, cb) {
                                if (typeof options === 'function') { cb = options; options = {}; }
                                return __callHost('management.uninstallSelf', [options || {}], cb);
                            },
                            onInstalled: __createEvent('management.onInstalled'),
                            onUninstalled: __createEvent('management.onUninstalled'),
                            onEnabled: __createEvent('management.onEnabled'),
                            onDisabled: __createEvent('management.onDisabled')
                        },
                        idle: {
                            queryState: function(detectionIntervalInSeconds, cb) { return __callHost('idle.queryState', [detectionIntervalInSeconds], cb); },
                            setDetectionInterval: function(intervalInSeconds, cb) { return __callHost('idle.setDetectionInterval', [intervalInSeconds], cb); },
                            onStateChanged: __createEvent('idle.onStateChanged')
                        },
                        tts: {
                            speak: function(utterance, options, cb) { return __callHost('tts.speak', [utterance, options || {}], cb); },
                            stop: function(cb) { return __callHost('tts.stop', [], cb); },
                            pause: function(cb) { return __callHost('tts.pause', [], cb); },
                            resume: function(cb) { return __callHost('tts.resume', [], cb); },
                            isSpeaking: function(cb) { return __callHost('tts.isSpeaking', [], cb); },
                            getVoices: function(cb) { return __callHost('tts.getVoices', [], cb); },
                            onEvent: __createEvent('tts.onEvent')
                        },
                        search: {
                            query: function(queryInfo, cb) { return __callHost('search.query', [queryInfo || {}], cb); }
                        },
                        notifications: {
                            TemplateType: {
                                BASIC: 'basic',
                                IMAGE: 'image',
                                LIST: 'list',
                                PROGRESS: 'progress'
                            },
                            PermissionLevel: {
                                GRANTED: 'granted',
                                DENIED: 'denied'
                            },
                            create: function(idOrOptions, optionsOrCb, cb) {
                                var notifId = '';
                                var opts = {};
                                var callbackFn = undefined;
                                if (typeof idOrOptions === 'string' || idOrOptions === null || idOrOptions === undefined) {
                                    notifId = typeof idOrOptions === 'string' ? idOrOptions : '';
                                    opts = (optionsOrCb && typeof optionsOrCb === 'object') ? optionsOrCb : {};
                                    callbackFn = typeof cb === 'function' ? cb : (typeof optionsOrCb === 'function' ? optionsOrCb : undefined);
                                } else if (typeof idOrOptions === 'object') {
                                    opts = idOrOptions || {};
                                    callbackFn = typeof optionsOrCb === 'function' ? optionsOrCb : (typeof cb === 'function' ? cb : undefined);
                                }
                                var callArgs = notifId ? [notifId, opts] : [opts];
                                var unwrapId = function(res) {
                                    return (res && typeof res === 'object' && typeof res.notificationId === 'string') ? res.notificationId : res;
                                };
                                if (typeof callbackFn === 'function') {
                                    return __callHost('notifications.create', callArgs, function(res) { callbackFn(unwrapId(res)); });
                                }
                                return __callHost('notifications.create', callArgs).then(unwrapId);
                            },
                            update: function(id, options, cb) {
                                var unwrapUpdated = function(res) {
                                    return (res && typeof res === 'object' && typeof res.updated === 'boolean') ? res.updated : res;
                                };
                                if (typeof cb === 'function') {
                                    return __callHost('notifications.update', [id, options || {}], function(res) { cb(unwrapUpdated(res)); });
                                }
                                return __callHost('notifications.update', [id, options || {}]).then(unwrapUpdated);
                            },
                            clear: function(id, cb) {
                                var unwrapCleared = function(res) {
                                    return (res && typeof res === 'object' && typeof res.cleared === 'boolean') ? res.cleared : res;
                                };
                                if (typeof cb === 'function') {
                                    return __callHost('notifications.clear', [id], function(res) { cb(unwrapCleared(res)); });
                                }
                                return __callHost('notifications.clear', [id]).then(unwrapCleared);
                            },
                            getAll: function(cb) { return __callHost('notifications.getAll', [], cb); },
                            getPermissionLevel: function(cb) { return __callHost('notifications.getPermissionLevel', [], cb); },
                            onClosed: __createEvent('notifications.onClosed'),
                            onClicked: __createEvent('notifications.onClicked'),
                            onButtonClicked: __createEvent('notifications.onButtonClicked'),
                            onShowSettings: __createEvent('notifications.onShowSettings')
                        },
                        sidePanel: {
                            setOptions: function(options, cb) { return __callHost('sidePanel.setOptions', [options || {}], cb); },
                            getOptions: function(options, cb) { return __callHost('sidePanel.getOptions', [options || {}], cb); },
                            setPanelBehavior: function(options, cb) { return __callHost('sidePanel.setPanelBehavior', [options || {}], cb); },
                            getPanelBehavior: function(cb) { return __callHost('sidePanel.getPanelBehavior', [], cb); },
                            open: function(options, cb) { return __callHost('sidePanel.open', [options || {}], cb); }
                        },
                        omnibox: {
                            setDefaultSuggestion: function(suggestion, cb) { return __callHost('omnibox.setDefaultSuggestion', [suggestion || {}], cb); },
                            onInputStarted: __createEvent('omnibox.onInputStarted'),
                            onInputChanged: __createEvent('omnibox.onInputChanged'),
                            onInputEntered: __createEvent('omnibox.onInputEntered'),
                            onInputCancelled: __createEvent('omnibox.onInputCancelled'),
                            onDeleteSuggestion: __createEvent('omnibox.onDeleteSuggestion')
                        },
                        commands: {
                            getAll: function(cb) { return __callHost('commands.getAll', [], cb); },
                            onCommand: __createEvent('commands.onCommand')
                        },
                        topSites: {
                            get: function(cb) { return __callHost('topSites.get', [], cb); }
                        },
                        system: {
                            cpu: { getInfo: function(cb) { return __callHost('system.cpu.getInfo', [], cb); } },
                            memory: { getInfo: function(cb) { return __callHost('system.memory.getInfo', [], cb); } },
                            storage: { getInfo: function(cb) { return __callHost('system.storage.getInfo', [], cb); } },
                            display: { getInfo: function(cb) { return __callHost('system.display.getInfo', [], cb); } }
                        },
                        fontSettings: {
                            getFont: function(details, cb) { return __callHost('fontSettings.getFont', [details || {}], cb); },
                            setFont: function(details, cb) { return __callHost('fontSettings.setFont', [details || {}], cb); },
                            clearFont: function(details, cb) { return __callHost('fontSettings.clearFont', [details || {}], cb); },
                            getFontList: function(cb) { return __callHost('fontSettings.getFontList', [], cb); },
                            getDefaultFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.getDefaultFontSize', [details || {}], cb);
                            },
                            setDefaultFontSize: function(details, cb) { return __callHost('fontSettings.setDefaultFontSize', [details || {}], cb); },
                            clearDefaultFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.clearDefaultFontSize', [details || {}], cb);
                            },
                            getDefaultFixedFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.getDefaultFixedFontSize', [details || {}], cb);
                            },
                            setDefaultFixedFontSize: function(details, cb) { return __callHost('fontSettings.setDefaultFixedFontSize', [details || {}], cb); },
                            clearDefaultFixedFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.clearDefaultFixedFontSize', [details || {}], cb);
                            },
                            getMinimumFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.getMinimumFontSize', [details || {}], cb);
                            },
                            setMinimumFontSize: function(details, cb) { return __callHost('fontSettings.setMinimumFontSize', [details || {}], cb); },
                            clearMinimumFontSize: function(details, cb) {
                                if (typeof details === 'function') { cb = details; details = {}; }
                                return __callHost('fontSettings.clearMinimumFontSize', [details || {}], cb);
                            },
                            onFontChanged: __createEvent('fontSettings.onFontChanged'),
                            onDefaultFontSizeChanged: __createEvent('fontSettings.onDefaultFontSizeChanged'),
                            onDefaultFixedFontSizeChanged: __createEvent('fontSettings.onDefaultFixedFontSizeChanged'),
                            onMinimumFontSizeChanged: __createEvent('fontSettings.onMinimumFontSizeChanged')
                        },
                        webRequest: {
                            MAX_HANDLER_BEHAVIOR_CHANGED_CALLS_PER_10_MINUTES: 20,
                            ResourceType: {
                                MAIN_FRAME: 'main_frame',
                                SUB_FRAME: 'sub_frame',
                                STYLESHEET: 'stylesheet',
                                SCRIPT: 'script',
                                IMAGE: 'image',
                                FONT: 'font',
                                OBJECT: 'object',
                                XMLHTTPREQUEST: 'xmlhttprequest',
                                PING: 'ping',
                                CSP_REPORT: 'csp_report',
                                MEDIA: 'media',
                                WEBSOCKET: 'websocket',
                                WEBBUNDLE: 'webbundle',
                                OTHER: 'other'
                            },
                            OnBeforeRequestOptions: {
                                BLOCKING: 'blocking',
                                REQUEST_BODY: 'requestBody'
                            },
                            OnBeforeSendHeadersOptions: {
                                REQUEST_HEADERS: 'requestHeaders',
                                BLOCKING: 'blocking',
                                EXTRA_HEADERS: 'extraHeaders'
                            },
                            OnHeadersReceivedOptions: {
                                BLOCKING: 'blocking',
                                RESPONSE_HEADERS: 'responseHeaders',
                                EXTRA_HEADERS: 'extraHeaders'
                            },
                            OnAuthRequiredOptions: {
                                RESPONSE_HEADERS: 'responseHeaders',
                                BLOCKING: 'blocking',
                                ASYNC_BLOCKING: 'asyncBlocking',
                                EXTRA_HEADERS: 'extraHeaders'
                            },
                            handlerBehaviorChanged: function(cb) {
                                var p = Promise.resolve();
                                if (typeof cb === 'function') p.then(function() { cb(); });
                                return p;
                            },
                            onBeforeRequest: __createEvent('webRequest.onBeforeRequest'),
                            onBeforeSendHeaders: __createEvent('webRequest.onBeforeSendHeaders'),
                            onSendHeaders: __createEvent('webRequest.onSendHeaders'),
                            onHeadersReceived: __createEvent('webRequest.onHeadersReceived'),
                            onAuthRequired: __createEvent('webRequest.onAuthRequired'),
                            onResponseStarted: __createEvent('webRequest.onResponseStarted'),
                            onBeforeRedirect: __createEvent('webRequest.onBeforeRedirect'),
                            onCompleted: __createEvent('webRequest.onCompleted'),
                            onErrorOccurred: __createEvent('webRequest.onErrorOccurred')
                        },
                        browsingData: {
                            remove: function(options, dataToRemove, cb) {
                                var opts = Object.assign({}, options || {});
                                if (dataToRemove && typeof dataToRemove === 'object') opts.dataToRemove = dataToRemove;
                                return __callHost('browsingData.remove', [opts], cb);
                            },
                            removeHistory: function(options, cb) { return __callHost('browsingData.removeHistory', [options || {}], cb); },
                            removeDownloads: function(options, cb) { return __callHost('browsingData.removeDownloads', [options || {}], cb); },
                            removeCookies: function(options, cb) { return __callHost('browsingData.removeCookies', [options || {}], cb); },
                            removeBookmarks: function(options, cb) { return __callHost('browsingData.removeBookmarks', [options || {}], cb); },
                            removeCache: function(options, cb) { return __callHost('browsingData.removeCache', [options || {}], cb); },
                            settings: function(cb) { return __callHost('browsingData.settings', [], cb); }
                        },
                        power: {
                            requestKeepAwake: function(level) { return __callHost('power.requestKeepAwake', [String(level || 'system')]); },
                            releaseKeepAwake: function() { return __callHost('power.releaseKeepAwake', []); }
                        },
                        identity: {
                            getRedirectURL: function(path) {
                                var cleanPath = path ? String(path).replace(/^\/+/, '') : '';
                                return 'https://' + String(extId || '').toLowerCase() + '.chromiumapp.org/' + cleanPath;
                            },
                            getAuthToken: function(details, cb) { return __callHost('identity.getAuthToken', [details || {}], cb); },
                            launchWebAuthFlow: function(details, cb) { return __callHost('identity.launchWebAuthFlow', [details || {}], cb); },
                            getProfileUserInfo: function(details, cb) { return __callHost('identity.getProfileUserInfo', [details || {}], cb); },
                            removeCachedAuthToken: function(details, cb) { return __callHost('identity.removeCachedAuthToken', [details || {}], cb); },
                            clearAllCachedAuthTokens: function(cb) { return __callHost('identity.clearAllCachedAuthTokens', [], cb); },
                            onSignInChanged: __createEvent('identity.onSignInChanged')
                        },
                        desktopCapture: {
                            chooseDesktopMedia: function(sources, targetTab, cb) {
                                var callback = typeof targetTab === 'function' ? targetTab : cb;
                                return __callHost('desktopCapture.chooseDesktopMedia', [sources || [], typeof targetTab === 'object' ? targetTab : {}], callback);
                            },
                            cancelChooseDesktopMedia: function(id) { return __callHost('desktopCapture.cancelChooseDesktopMedia', [Number(id || -1)]); }
                        },
                        debugger: {
                            attach: function(target, requiredVersion, cb) { return __callHost('debugger.attach', [target || {}, String(requiredVersion || '1.3')], cb); },
                            detach: function(target, cb) { return __callHost('debugger.detach', [target || {}], cb); },
                            sendCommand: function(target, method, commandParams, cb) {
                                var callback = typeof commandParams === 'function' ? commandParams : cb;
                                var params = typeof commandParams === 'object' ? commandParams : {};
                                return __callHost('debugger.sendCommand', [target || {}, String(method || ''), params], callback);
                            },
                            getTargets: function(cb) { return __callHost('debugger.getTargets', [], cb); },
                            onEvent: __createEvent('debugger.onEvent'),
                            onDetach: __createEvent('debugger.onDetach')
                        },
                        dns: {
                            resolve: function(hostname, cb) { return __callHost('dns.resolve', [String(hostname || '')], cb); }
                        },
                        sockets: {
                            tcp: {
                                create: function(props, cb) {
                                    if (typeof props === 'function') { cb = props; props = {}; }
                                    return __callHost('sockets.tcp.create', [props || {}], cb);
                                },
                                update: function(socketId, props, cb) { return __callHost('sockets.tcp.update', [socketId, props || {}], cb); },
                                setPaused: function(socketId, paused, cb) { return __callHost('sockets.tcp.setPaused', [socketId, !!paused], cb); },
                                setKeepAlive: function(socketId, enable, delay, cb) {
                                    if (typeof delay === 'function') { cb = delay; delay = 0; }
                                    return __callHost('sockets.tcp.setKeepAlive', [socketId, !!enable, delay || 0], cb);
                                },
                                setNoDelay: function(socketId, noDelay, cb) { return __callHost('sockets.tcp.setNoDelay', [socketId, !!noDelay], cb); },
                                connect: function(socketId, peerAddress, peerPort, cb) { return __callHost('sockets.tcp.connect', [socketId, String(peerAddress || ''), Number(peerPort || 0)], cb); },
                                disconnect: function(socketId, cb) { return __callHost('sockets.tcp.disconnect', [socketId], cb); },
                                send: function(socketId, data, cb) {
                                    var bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : (ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(0));
                                    var b64 = __uint8ToBase64(bytes);
                                    return __callHost('sockets.tcp.send', [socketId, b64], cb);
                                },
                                close: function(socketId, cb) { return __callHost('sockets.tcp.close', [socketId], cb); },
                                getInfo: function(socketId, cb) { return __callHost('sockets.tcp.getInfo', [socketId], cb); },
                                getSockets: function(cb) { return __callHost('sockets.tcp.getSockets', [], cb); },
                                onReceive: __createEvent('sockets.tcp.onReceive'),
                                onReceiveError: __createEvent('sockets.tcp.onReceiveError')
                            },
                            tcpServer: {
                                create: function(props, cb) {
                                    if (typeof props === 'function') { cb = props; props = {}; }
                                    return __callHost('sockets.tcpServer.create', [props || {}], cb);
                                },
                                listen: function(socketId, address, port, backlog, cb) {
                                    if (typeof backlog === 'function') { cb = backlog; backlog = 5; }
                                    return __callHost('sockets.tcpServer.listen', [socketId, String(address || '0.0.0.0'), Number(port || 0), backlog || 5], cb);
                                },
                                disconnect: function(socketId, cb) { return __callHost('sockets.tcpServer.disconnect', [socketId], cb); },
                                close: function(socketId, cb) { return __callHost('sockets.tcpServer.close', [socketId], cb); },
                                setPaused: function(socketId, paused, cb) { return __callHost('sockets.tcpServer.setPaused', [socketId, !!paused], cb); },
                                getInfo: function(socketId, cb) { return __callHost('sockets.tcpServer.getInfo', [socketId], cb); },
                                getSockets: function(cb) { return __callHost('sockets.tcpServer.getSockets', [], cb); },
                                onAccept: __createEvent('sockets.tcpServer.onAccept'),
                                onAcceptError: __createEvent('sockets.tcpServer.onAcceptError')
                            },
                            udp: {
                                create: function(props, cb) {
                                    if (typeof props === 'function') { cb = props; props = {}; }
                                    return __callHost('sockets.udp.create', [props || {}], cb);
                                },
                                bind: function(socketId, address, port, cb) { return __callHost('sockets.udp.bind', [socketId, String(address || '0.0.0.0'), Number(port || 0)], cb); },
                                send: function(socketId, data, address, port, cb) {
                                    var bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : (ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(0));
                                    var b64 = __uint8ToBase64(bytes);
                                    return __callHost('sockets.udp.send', [socketId, b64, String(address || ''), Number(port || 0)], cb);
                                },
                                close: function(socketId, cb) { return __callHost('sockets.udp.close', [socketId], cb); },
                                setPaused: function(socketId, paused, cb) { return __callHost('sockets.udp.setPaused', [socketId, !!paused], cb); },
                                joinGroup: function(socketId, address, cb) { return __callHost('sockets.udp.joinGroup', [socketId, String(address || '')], cb); },
                                leaveGroup: function(socketId, address, cb) { return __callHost('sockets.udp.leaveGroup', [socketId, String(address || '')], cb); },
                                setMulticastTimeToLive: function(socketId, ttl, cb) { return __callHost('sockets.udp.setMulticastTimeToLive', [socketId, Number(ttl || 1)], cb); },
                                setMulticastLoopbackMode: function(socketId, enabled, cb) { return __callHost('sockets.udp.setMulticastLoopbackMode', [socketId, !!enabled], cb); },
                                setBroadcast: function(socketId, enabled, cb) { return __callHost('sockets.udp.setBroadcast', [socketId, !!enabled], cb); },
                                getInfo: function(socketId, cb) { return __callHost('sockets.udp.getInfo', [socketId], cb); },
                                getSockets: function(cb) { return __callHost('sockets.udp.getSockets', [], cb); },
                                onReceive: __createEvent('sockets.udp.onReceive'),
                                onReceiveError: __createEvent('sockets.udp.onReceiveError')
                            }
                        },
                        socket: {
                            create: function(type, opts, cb) {
                                if (typeof opts === 'function') { cb = opts; opts = {}; }
                                return __callHost('socket.create', [String(type || 'tcp'), opts || {}], cb);
                            },
                            connect: function(id, host, port, cb) { return __callHost('socket.connect', [id, String(host || ''), Number(port || 0)], cb); },
                            write: function(id, data, cb) {
                                var bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(0);
                                var b64 = __uint8ToBase64(bytes);
                                return __callHost('socket.write', [id, b64], cb);
                            },
                            disconnect: function(id, cb) { return __callHost('socket.disconnect', [id], cb); },
                            destroy: function(id, cb) { return __callHost('socket.destroy', [id], cb); },
                            getInfo: function(id, cb) { return __callHost('socket.getInfo', [id], cb); }
                        },
                        cast: {
                            channel: {
                                open: function(connectInfo, cb) { return __callHost('cast.channel.open', [connectInfo || {}], cb); },
                                send: function(channel, message, cb) { return __callHost('cast.channel.send', [channel || {}, message], cb); },
                                close: function(channel, cb) { return __callHost('cast.channel.close', [channel || {}], cb); },
                                onMessage: __createEvent('cast.channel.onMessage'),
                                onError: __createEvent('cast.channel.onError')
                            }
                        },
                        networking: {
                            config: {
                                setNetworkFilter: function(networks, cb) { return __callHost('networking.config.setNetworkFilter', [networks || []], cb); },
                                finishAuthentication: function(guid, result, cb) { return __callHost('networking.config.finishAuthentication', [guid, result], cb); },
                                onCaptivePortalDetected: __createEvent('networking.config.onCaptivePortalDetected')
                            },
                            private: {
                                getNetworks: function(filter, cb) {
                                    if (typeof filter === 'function') { cb = filter; filter = {}; }
                                    return __callHost('networking.private.getNetworks', [filter || {}], cb);
                                },
                                getState: function(guid, cb) { return __callHost('networking.private.getState', [String(guid || '')], cb); },
                                getEnabledNetworkTypes: function(cb) { return __callHost('networking.private.getEnabledNetworkTypes', [], cb); }
                            }
                        },
                        usb: {
                            getDevices: function(opts, cb) { return __callHost('usb.getDevices', [opts || {}], cb); },
                            openDevice: function(dev, cb) { return __callHost('usb.openDevice', [dev || {}], cb); },
                            closeDevice: function(handle, cb) { return __callHost('usb.closeDevice', [handle || {}], cb); }
                        },
                        hid: {
                            getDevices: function(opts, cb) { return __callHost('hid.getDevices', [opts || {}], cb); },
                            connect: function(devId, cb) { return __callHost('hid.connect', [devId], cb); },
                            disconnect: function(connId, cb) { return __callHost('hid.disconnect', [connId], cb); }
                        },
                        serial: {
                            getDevices: function(cb) { return __callHost('serial.getDevices', [], cb); },
                            connect: function(path, opts, cb) {
                                if (typeof opts === 'function') { cb = opts; opts = {}; }
                                return __callHost('serial.connect', [String(path || ''), opts || {}], cb);
                            },
                            disconnect: function(connId, cb) { return __callHost('serial.disconnect', [connId], cb); },
                            getConnections: function(cb) { return __callHost('serial.getConnections', [], cb); }
                        },
                        audio: {
                            getDevices: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('audio.getDevices', [filter || {}], cb);
                            },
                            getMute: function(streamType, cb) { return __callHost('audio.getMute', [String(streamType || 'output')], cb); },
                            setMute: function(streamType, isMuted, cb) { return __callHost('audio.setMute', [String(streamType || 'output'), !!isMuted], cb); },
                            setActiveDevices: function(ids, cb) { return __callHost('audio.setActiveDevices', [ids || []], cb); }
                        },
                        bluetooth: {
                            getAdapterState: function(cb) { return __callHost('bluetooth.getAdapterState', [], cb); },
                            getDevices: function(filter, cb) {
                                if (typeof filter === 'function') { cb = filter; filter = {}; }
                                return __callHost('bluetooth.getDevices', [filter || {}], cb);
                            },
                            startDiscovery: function(cb) { return __callHost('bluetooth.startDiscovery', [], cb); },
                            stopDiscovery: function(cb) { return __callHost('bluetooth.stopDiscovery', [], cb); }
                        },
                        bluetoothLowEnergy: {
                            connect: function(addr, props, cb) {
                                if (typeof props === 'function') { cb = props; props = {}; }
                                return __callHost('bluetoothLowEnergy.connect', [String(addr || ''), props || {}], cb);
                            },
                            disconnect: function(addr, cb) { return __callHost('bluetoothLowEnergy.disconnect', [String(addr || '')], cb); },
                            getServices: function(addr, cb) { return __callHost('bluetoothLowEnergy.getServices', [String(addr || '')], cb); }
                        },
                        bluetoothSocket: {
                            create: function(props, cb) {
                                if (typeof props === 'function') { cb = props; props = {}; }
                                return __callHost('bluetoothSocket.create', [props || {}], cb);
                            },
                            close: function(id, cb) { return __callHost('bluetoothSocket.close', [id], cb); },
                            getSockets: function(cb) { return __callHost('bluetoothSocket.getSockets', [], cb); }
                        },
                        printerProvider: {
                            onGetPrintersRequested: __createEvent('printerProvider.onGetPrintersRequested'),
                            onGetCapabilityRequested: __createEvent('printerProvider.onGetCapabilityRequested'),
                            onPrintRequested: __createEvent('printerProvider.onPrintRequested')
                        },
                        documentScan: {
                            scan: function(opts, cb) { return __callHost('documentScan.scan', [opts || {}], cb); }
                        },
                        webcamPrivate: {
                            get: function(id, cb) { return __callHost('webcamPrivate.get', [String(id || '')], cb); },
                            set: function(id, cfg, cb) { return __callHost('webcamPrivate.set', [String(id || ''), cfg || {}], cb); },
                            reset: function(id, cfg, cb) { return __callHost('webcamPrivate.reset', [String(id || ''), cfg || {}], cb); }
                        },
                        app: {
                            runtime: {
                                onLaunched: __createEvent('app.runtime.onLaunched'),
                                onRestarted: __createEvent('app.runtime.onRestarted'),
                                onEmbedRequested: __createEvent('app.runtime.onEmbedRequested')
                            },
                            window: {
                                create: function(url, opts, cb) {
                                    if (typeof opts === 'function') { cb = opts; opts = {}; }
                                    return __callHost('app.window.create', [String(url || ''), opts || {}], cb);
                                },
                                getAll: function() { return __callHost('app.window.getAll', []); },
                                current: function() { return __callHost('app.window.current', []); },
                                onClosed: __createEvent('app.window.onClosed')
                            }
                        },
                        fileSystem: {
                            retainEntry: function(entry) { return __callHost('fileSystem.retainEntry', [entry || {}]); },
                            restoreEntry: function(id, cb) { return __callHost('fileSystem.restoreEntry', [String(id || '')], cb); },
                            isRestorable: function(id, cb) { return __callHost('fileSystem.isRestorable', [String(id || '')], cb); },
                            getDisplayPath: function(entry, cb) { return __callHost('fileSystem.getDisplayPath', [entry || {}], cb); }
                        },
                        virtualKeyboard: {
                            restrictFeatures: function(restrictions, cb) { return __callHost('virtualKeyboard.restrictFeatures', [restrictions || {}], cb); }
                        },
                        diagnostics: {
                            sendPacket: function(opts, cb) { return __callHost('diagnostics.sendPacket', [opts || {}], cb); }
                        },
                        displaySource: {
                            getAvailableSinks: function(cb) { return __callHost('displaySource.getAvailableSinks', [], cb); }
                        },
                        pageCapture: {
                            saveAsMHTML: function(details, cb) { return __callHost('pageCapture.saveAsMHTML', [details || {}], cb); }
                        },
                        tabCapture: {
                            getCapturedTabs: function(cb) { return __callHost('tabCapture.getCapturedTabs', [], cb); },
                            onStatusChanged: __createEvent('tabCapture.onStatusChanged')
                        },
                        processes: {
                            getProcessInfo: function(ids, includeMemory, cb) { return __callHost('processes.getProcessInfo', [ids, !!includeMemory], cb); },
                            getProcessIdForTab: function(tabId, cb) { return __callHost('processes.getProcessIdForTab', [tabId], cb); }
                        },
                        mdns: {
                            forceDiscovery: function(cb) { return __callHost('mdns.forceDiscovery', [], cb); },
                            onServiceList: __createEvent('mdns.onServiceList')
                        },
                        declarativeContent: {
                            PageStateMatcher: function(props) { return Object.assign({ instanceType: 'declarativeContent.PageStateMatcher' }, props || {}); },
                            ShowAction: function() { return { instanceType: 'declarativeContent.ShowAction' }; },
                            ShowPageAction: function() { return { instanceType: 'declarativeContent.ShowPageAction' }; },
                            onPageChanged: __createEvent('declarativeContent.onPageChanged')
                        },
                        vpnProvider: {
                            createConfig: function(name, cb) { return __callHost('vpnProvider.createConfig', [String(name || '')], cb); },
                            destroyConfig: function(id, cb) { return __callHost('vpnProvider.destroyConfig', [String(id || '')], cb); },
                            setParameters: function(params, cb) { return __callHost('vpnProvider.setParameters', [params || {}], cb); },
                            sendPacket: function(data, cb) {
                                var bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(0);
                                var b64 = __uint8ToBase64(bytes);
                                return __callHost('vpnProvider.sendPacket', [b64], cb);
                            },
                            notifyConnectionStateChanged: function(state, cb) { return __callHost('vpnProvider.notifyConnectionStateChanged', [String(state || 'connected')], cb); },
                            onPlatformMessage: __createEvent('vpnProvider.onPlatformMessage'),
                            onPacketReceived: __createEvent('vpnProvider.onPacketReceived'),
                            onConfigCreated: __createEvent('vpnProvider.onConfigCreated'),
                            onConfigRemoved: __createEvent('vpnProvider.onConfigRemoved'),
                            onUIEvent: __createEvent('vpnProvider.onUIEvent')
                        },
                        developerPrivate: {
                            getExtensionsInfo: function(opts, cb) {
                                if (typeof opts === 'function') { cb = opts; opts = {}; }
                                return __callHost('developerPrivate.getExtensionsInfo', [opts || {}], cb);
                            },
                            reload: function(id, opts, cb) {
                                if (typeof opts === 'function') { cb = opts; opts = {}; }
                                return __callHost('developerPrivate.reload', [String(id || ''), opts || {}], cb);
                            }
                        },
                        settingsPrivate: {
                            getAllPrefs: function(cb) { return __callHost('settingsPrivate.getAllPrefs', [], cb); },
                            getPref: function(name, cb) { return __callHost('settingsPrivate.getPref', [String(name || '')], cb); },
                            setPref: function(name, val, pageId, cb) { return __callHost('settingsPrivate.setPref', [String(name || ''), val, pageId], cb); },
                            onPrefsChanged: __createEvent('settingsPrivate.onPrefsChanged')
                        },
                        autofillPrivate: {
                            getAddressList: function(cb) { return __callHost('autofillPrivate.getAddressList', [], cb); },
                            getCreditCardList: function(cb) { return __callHost('autofillPrivate.getCreditCardList', [], cb); }
                        },
                        passwordsPrivate: {
                            getSavedPasswordList: function(cb) { return __callHost('passwordsPrivate.getSavedPasswordList', [], cb); },
                            getPasswordExceptionList: function(cb) { return __callHost('passwordsPrivate.getPasswordExceptionList', [], cb); }
                        },
                        metricsPrivate: {
                            recordUserAction: function(name) { return __callHost('metricsPrivate.recordUserAction', [String(name || '')]); },
                            recordPercentage: function(name, val) { return __callHost('metricsPrivate.recordPercentage', [String(name || ''), Number(val || 0)]); }
                        },
                        activityLogPrivate: {
                            getExtensionActivities: function(filter, cb) { return __callHost('activityLogPrivate.getExtensionActivities', [filter || {}], cb); },
                            onExtensionActivity: __createEvent('activityLogPrivate.onExtensionActivity')
                        },
                        webstorePrivate: {
                            getBrowserLogin: function(cb) { return __callHost('webstorePrivate.getBrowserLogin', [], cb); },
                            getStoreLogin: function(cb) { return __callHost('webstorePrivate.getStoreLogin', [], cb); }
                        }
                    };
                    function __createChromeSetting(prefix, withResourceIdentifiers) {
                        var obj = {
                            get: function(details, cb) { return __callHost(prefix + '.get', [details || {}], cb); },
                            set: function(details, cb) { return __callHost(prefix + '.set', [details || {}], cb); },
                            clear: function(details, cb) { return __callHost(prefix + '.clear', [details || {}], cb); },
                            onChange: __createEvent(prefix + '.onChange')
                        };
                        if (withResourceIdentifiers) {
                            obj.getResourceIdentifiers = function(cb) { return __callHost(prefix + '.getResourceIdentifiers', [], cb); };
                        }
                        return obj;
                    }
                    global.chrome.proxy = {
                        settings: __createChromeSetting('proxy.settings', false),
                        onProxyError: __createEvent('proxy.onProxyError')
                    };
                    global.chrome.privacy = {
                        network: {
                            networkPredictionEnabled: __createChromeSetting('privacy.network.networkPredictionEnabled', false),
                            webRTCIPHandlingPolicy: __createChromeSetting('privacy.network.webRTCIPHandlingPolicy', false)
                        },
                        services: {
                            alternateErrorPagesEnabled: __createChromeSetting('privacy.services.alternateErrorPagesEnabled', false),
                            autofillEnabled: __createChromeSetting('privacy.services.autofillEnabled', false),
                            autofillAddressEnabled: __createChromeSetting('privacy.services.autofillAddressEnabled', false),
                            autofillCreditCardEnabled: __createChromeSetting('privacy.services.autofillCreditCardEnabled', false),
                            passwordSavingEnabled: __createChromeSetting('privacy.services.passwordSavingEnabled', false),
                            safeBrowsingEnabled: __createChromeSetting('privacy.services.safeBrowsingEnabled', false),
                            safeBrowsingExtendedReportingEnabled: __createChromeSetting('privacy.services.safeBrowsingExtendedReportingEnabled', false),
                            searchSuggestEnabled: __createChromeSetting('privacy.services.searchSuggestEnabled', false),
                            spellingServiceEnabled: __createChromeSetting('privacy.services.spellingServiceEnabled', false),
                            translationServiceEnabled: __createChromeSetting('privacy.services.translationServiceEnabled', false)
                        },
                        websites: {
                            thirdPartyCookiesAllowed: __createChromeSetting('privacy.websites.thirdPartyCookiesAllowed', false),
                            hyperlinkAuditingEnabled: __createChromeSetting('privacy.websites.hyperlinkAuditingEnabled', false),
                            referrersEnabled: __createChromeSetting('privacy.websites.referrersEnabled', false),
                            protectedContentEnabled: __createChromeSetting('privacy.websites.protectedContentEnabled', false),
                            doNotTrackEnabled: __createChromeSetting('privacy.websites.doNotTrackEnabled', false)
                        }
                    };
                    global.chrome.contentSettings = {};
                    ['cookies', 'images', 'javascript', 'location', 'plugins', 'popups', 'notifications', 'fullscreen', 'mouselock', 'microphone', 'camera', 'unsandboxedPlugins', 'automaticDownloads'].forEach(function(ct) {
                        global.chrome.contentSettings[ct] = __createChromeSetting('contentSettings.' + ct, true);
                    });
                    // MV2 compatibility aliases. Chrome exposes browserAction/pageAction for
                    // legacy manifests; internally both map to the action host adapter.
                    global.chrome.browserAction = global.chrome.action;
                    global.chrome.pageAction = global.chrome.action;
                    global.chrome.extension = {
                        inIncognitoContext: false,
                        getURL: global.chrome.runtime.getURL,
                        getManifest: global.chrome.runtime.getManifest,
                        isAllowedIncognitoAccess: function(cb) { return __callHost('extension.isAllowedIncognitoAccess', [], cb); },
                        isAllowedFileSchemeAccess: function(cb) { return __callHost('extension.isAllowedFileSchemeAccess', [], cb); },
                        getBackgroundPage: function(cb) {
                            var p = Promise.resolve(undefined);
                            if (typeof cb === 'function') p.then(cb);
                            return p;
                        }
                    };
                    global.browser = global.chrome;
                    if (__hasDnrPermission) {
                        global.chrome.declarativeNetRequest = __dnrApiObj;
                    }

                    // Web-platform primitives commonly used by MV3 service-worker extensions.
                    function __toUint8(input) {
                        if (!input) return new Uint8Array(0);
                        if (input instanceof Uint8Array) return input;
                        if (input instanceof ArrayBuffer) return new Uint8Array(input);
                        if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
                        return new Uint8Array(0);
                    }

                    if (typeof global.TextEncoder === 'undefined' || typeof __orionNativeUtf8Encode === 'function') {
                        global.TextEncoder = function TextEncoder() {
                            this.encoding = 'utf-8';
                        };
                        global.TextEncoder.prototype.encode = function(input) {
                            var str = input === undefined ? '' : String(input);
                            if (typeof __orionNativeUtf8Encode === 'function') {
                                return __orionNativeUtf8Encode(str);
                            }
                            var bytes = [];
                            for (var i = 0; i < str.length; i++) {
                                var c = str.charCodeAt(i);
                                if (c < 0x80) {
                                    bytes.push(c);
                                } else if (c < 0x800) {
                                    bytes.push(0xC0 | (c >> 6), 0x80 | (c & 0x3F));
                                } else if (c >= 0xD800 && c <= 0xDBFF && i + 1 < str.length) {
                                    var c2 = str.charCodeAt(i + 1);
                                    if (c2 >= 0xDC00 && c2 <= 0xDFFF) {
                                        var cp = 0x10000 + (((c - 0xD800) << 10) | (c2 - 0xDC00));
                                        bytes.push(0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3F), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F));
                                        i++;
                                    } else {
                                        bytes.push(0xEF, 0xBF, 0xBD);
                                    }
                                } else if (c >= 0xD800 && c <= 0xDFFF) {
                                    bytes.push(0xEF, 0xBF, 0xBD);
                                } else {
                                    bytes.push(0xE0 | (c >> 12), 0x80 | ((c >> 6) & 0x3F), 0x80 | (c & 0x3F));
                                }
                            }
                            return new Uint8Array(bytes);
                        };
                        global.TextEncoder.prototype.encodeInto = function(src, dest) {
                            var encoded = this.encode(src);
                            var len = Math.min(encoded.length, dest ? dest.length : 0);
                            if (dest && len > 0) dest.set(encoded.subarray(0, len));
                            return { read: len, written: len };
                        };
                    }

                    function __decodeUtf8Fallback(bytes, fatal, ignoreBOM) {
                        var start = (!ignoreBOM && bytes.length >= 3 && bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) ? 3 : 0;
                        var out = [];
                        var i = start;
                        var len = bytes.length;
                        while (i < len) {
                            var b0 = bytes[i];
                            if (b0 < 0x80) {
                                out.push(b0);
                                i += 1;
                            } else if ((b0 & 0xE0) === 0xC0) {
                                if (i + 1 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || b0 < 0xC2) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                out.push(((b0 & 0x1F) << 6) | (bytes[i + 1] & 0x3F));
                                i += 2;
                            } else if ((b0 & 0xF0) === 0xE0) {
                                if (i + 2 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || (bytes[i + 2] & 0xC0) !== 0x80) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                var cp3 = ((b0 & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F);
                                if (cp3 < 0x800 || (cp3 >= 0xD800 && cp3 <= 0xDFFF)) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                out.push(cp3);
                                i += 3;
                            } else if ((b0 & 0xF8) === 0xF0) {
                                if (i + 3 >= len || (bytes[i + 1] & 0xC0) !== 0x80 || (bytes[i + 2] & 0xC0) !== 0x80 || (bytes[i + 3] & 0xC0) !== 0x80) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                var cp4 = ((b0 & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) | ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
                                if (cp4 < 0x10000 || cp4 > 0x10FFFF) {
                                    if (fatal) throw new TypeError('The encoded data was not valid.');
                                    out.push(0xFFFD); i += 1; continue;
                                }
                                cp4 -= 0x10000;
                                out.push(0xD800 + (cp4 >> 10), 0xDC00 + (cp4 & 0x3FF));
                                i += 4;
                            } else {
                                if (fatal) throw new TypeError('The encoded data was not valid.');
                                out.push(0xFFFD);
                                i += 1;
                            }
                            if (out.length >= 16384) {
                                // flushed later cleanly by chunking loop
                            }
                        }
                        var parts = [];
                        for (var k = 0; k < out.length; k += 8192) {
                            parts.push(String.fromCharCode.apply(null, out.slice(k, Math.min(k + 8192, out.length))));
                        }
                        return parts.join('');
                    }

                    if (typeof global.TextDecoder === 'undefined' || typeof __orionNativeUtf8Decode === 'function') {
                        global.TextDecoder = function TextDecoder(label, options) {
                            var enc = String(label || 'utf-8').trim().toLowerCase();
                            if (enc === 'utf8' || enc === 'unicode-1-1-utf-8') enc = 'utf-8';
                            if (enc === 'latin1' || enc === 'iso-8859-1' || enc === 'ascii' || enc === 'us-ascii') enc = 'windows-1252';
                            this.encoding = enc;
                            this.fatal = !!(options && options.fatal);
                            this.ignoreBOM = !!(options && options.ignoreBOM);
                            this._pending = null;
                            this._bomSeen = false;
                        };
                        global.TextDecoder.prototype.decode = function(input, options) {
                            var stream = !!(options && options.stream);
                            var chunk = __toUint8(input);
                            if (this._pending && this._pending.length > 0) {
                                var combined = new Uint8Array(this._pending.length + chunk.length);
                                combined.set(this._pending, 0);
                                combined.set(chunk, this._pending.length);
                                chunk = combined;
                                this._pending = null;
                            }
                            if (chunk.length === 0) return '';

                            if (this.encoding === 'windows-1252') {
                                var lp = [];
                                for (var i = 0; i < chunk.length; i += 8192) {
                                    lp.push(String.fromCharCode.apply(null, chunk.subarray(i, Math.min(i + 8192, chunk.length))));
                                }
                                return lp.join('');
                            }
                            if (this.encoding === 'utf-16le' || this.encoding === 'utf-16') {
                                if (stream && (chunk.length % 2) === 1) {
                                    this._pending = chunk.slice(chunk.length - 1);
                                    chunk = chunk.subarray(0, chunk.length - 1);
                                }
                                var codes = [];
                                for (var u = 0; u + 1 < chunk.length; u += 2) {
                                    codes.push(chunk[u] | (chunk[u + 1] << 8));
                                }
                                return String.fromCharCode.apply(null, codes);
                            }

                            if (stream && chunk.length > 0) {
                                // Hold back incomplete trailing multi-byte UTF-8 sequence when streaming.
                                var hold = 0;
                                var tailStart = Math.max(0, chunk.length - 3);
                                for (var p = chunk.length - 1; p >= tailStart; p--) {
                                    var b = chunk[p];
                                    if (b < 0x80) break;
                                    if ((b & 0xC0) === 0xC0) {
                                        var need = (b & 0xE0) === 0xC0 ? 2 : ((b & 0xF0) === 0xE0 ? 3 : ((b & 0xF8) === 0xF0 ? 4 : 1));
                                        var avail = chunk.length - p;
                                        if (avail < need) hold = avail;
                                        break;
                                    }
                                }
                                if (hold > 0) {
                                    this._pending = chunk.slice(chunk.length - hold);
                                    chunk = chunk.subarray(0, chunk.length - hold);
                                }
                            }
                            if (chunk.length === 0) return '';
                            var effectiveIgnoreBom = this.ignoreBOM || this._bomSeen;
                            if (!effectiveIgnoreBom && chunk.length >= 3 && chunk[0] === 0xEF && chunk[1] === 0xBB && chunk[2] === 0xBF) {
                                this._bomSeen = true;
                            } else if (chunk.length >= 3) {
                                this._bomSeen = true;
                            }
                            if (typeof __orionNativeUtf8Decode === 'function') {
                                return __orionNativeUtf8Decode(chunk, this.fatal, effectiveIgnoreBom);
                            }
                            return __decodeUtf8Fallback(chunk, this.fatal, effectiveIgnoreBom);
                        };
                    }

                    if (typeof global.performance === 'undefined') {
                        var __perfStart = Date.now();
                        var __perfEntries = [];
                        global.performance = {
                            timeOrigin: __perfStart,
                            now: function() { return Date.now() - __perfStart; },
                            mark: function(name, options) {
                                var entry = {
                                    name: String(name || ''),
                                    entryType: 'mark',
                                    startTime: (options && typeof options.startTime === 'number') ? options.startTime : (Date.now() - __perfStart),
                                    duration: 0,
                                    detail: (options && options.detail !== undefined) ? options.detail : null,
                                    toJSON: function() { return { name: this.name, entryType: this.entryType, startTime: this.startTime, duration: this.duration, detail: this.detail }; }
                                };
                                __perfEntries.push(entry);
                                if (__perfEntries.length > 500) __perfEntries.shift();
                                return entry;
                            },
                            measure: function(name, startOrOptions, endMark) {
                                var nowVal = Date.now() - __perfStart;
                                var startTime = 0;
                                var endTime = nowVal;
                                var detail = null;
                                var findMark = function(mName) {
                                    for (var i = __perfEntries.length - 1; i >= 0; i--) {
                                        if (__perfEntries[i].name === mName) return __perfEntries[i].startTime;
                                    }
                                    return 0;
                                };
                                if (typeof startOrOptions === 'string') {
                                    startTime = findMark(startOrOptions);
                                    if (typeof endMark === 'string') endTime = findMark(endMark);
                                } else if (startOrOptions && typeof startOrOptions === 'object') {
                                    detail = startOrOptions.detail !== undefined ? startOrOptions.detail : null;
                                    if (typeof startOrOptions.start === 'number') startTime = startOrOptions.start;
                                    else if (typeof startOrOptions.start === 'string') startTime = findMark(startOrOptions.start);
                                    if (typeof startOrOptions.end === 'number') endTime = startOrOptions.end;
                                    else if (typeof startOrOptions.end === 'string') endTime = findMark(startOrOptions.end);
                                    else if (typeof startOrOptions.duration === 'number') endTime = startTime + startOrOptions.duration;
                                }
                                var entry = {
                                    name: String(name || ''),
                                    entryType: 'measure',
                                    startTime: startTime,
                                    duration: Math.max(0, endTime - startTime),
                                    detail: detail,
                                    toJSON: function() { return { name: this.name, entryType: this.entryType, startTime: this.startTime, duration: this.duration, detail: this.detail }; }
                                };
                                __perfEntries.push(entry);
                                if (__perfEntries.length > 500) __perfEntries.shift();
                                return entry;
                            },
                            clearMarks: function(name) {
                                __perfEntries = __perfEntries.filter(function(e) { return e.entryType !== 'mark' || (name !== undefined && e.name !== name); });
                            },
                            clearMeasures: function(name) {
                                __perfEntries = __perfEntries.filter(function(e) { return e.entryType !== 'measure' || (name !== undefined && e.name !== name); });
                            },
                            getEntries: function() { return __perfEntries.slice(); },
                            getEntriesByName: function(name, type) {
                                return __perfEntries.filter(function(e) { return e.name === name && (!type || e.entryType === type); });
                            },
                            getEntriesByType: function(type) {
                                return __perfEntries.filter(function(e) { return e.entryType === type; });
                            },
                            toJSON: function() { return { timeOrigin: __perfStart }; }
                        };
                    }

                    if (typeof global.crypto === 'undefined') {
                        global.crypto = {};
                    }
                    if (typeof global.crypto.getRandomValues !== 'function' || typeof __orionNativeCryptoRandom === 'function') {
                        global.crypto.getRandomValues = function(typedArray) {
                            if (typeof __orionNativeCryptoRandom === 'function') {
                                return __orionNativeCryptoRandom(typedArray);
                            }
                            if (!typedArray || !ArrayBuffer.isView(typedArray)) {
                                throw new TypeError("Failed to execute 'getRandomValues' on 'Crypto': parameter 1 is not of type 'ArrayBufferView'.");
                            }
                            var bytes = new Uint8Array(typedArray.buffer, typedArray.byteOffset, typedArray.byteLength);
                            if (bytes.byteLength > 65536) {
                                throw new global.DOMException("QuotaExceededError: ArrayBufferView byteLength exceeds 65536", "QuotaExceededError");
                            }
                            for (var i = 0; i < bytes.length; i++) {
                                bytes[i] = Math.floor(Math.random() * 256);
                            }
                            return typedArray;
                        };
                    }
                    if (typeof global.crypto.randomUUID !== 'function') {
                        global.crypto.randomUUID = function() {
                            var b = new Uint8Array(16);
                            global.crypto.getRandomValues(b);
                            b[6] = (b[6] & 0x0f) | 0x40;
                            b[8] = (b[8] & 0x3f) | 0x80;
                            var hex = '';
                            for (var i = 0; i < 16; i++) {
                                if (i === 4 || i === 6 || i === 8 || i === 10) hex += '-';
                                hex += ('0' + b[i].toString(16)).slice(-2);
                            }
                            return hex;
                        };
                    }
                    if (typeof global.crypto.subtle === 'undefined') {
                        function __serializeCryptoAlg(alg) {
                            if (typeof alg === 'string' || !alg || typeof alg !== 'object') return alg;
                            var out = {};
                            Object.keys(alg).forEach(function(k) {
                                var v = alg[k];
                                if (k === 'iv' || k === 'counter' || k === 'salt' || k === 'info' || k === 'label' || k === 'additionalData') {
                                    out[k + 'Base64'] = __uint8ToBase64(__toUint8(v));
                                } else if (k === 'public' && v && v.__keyId) {
                                    out.publicKeyId = v.__keyId;
                                } else {
                                    out[k] = v;
                                }
                            });
                            return out;
                        }
                        function __cryptoErrorFromHost(err) {
                            var msg = (err && err.message) ? String(err.message) : String(err || 'OperationError');
                            var m = msg.match(/^([A-Za-z]+Error):\s*/);
                            if (m) return new global.DOMException(msg.slice(m[0].length), m[1]);
                            return err instanceof Error ? err : new global.DOMException(msg, 'OperationError');
                        }
                        function __cryptoCall(op, payload) {
                            return __callHost('runtime.crypto.' + op, [payload]).catch(function(err) {
                                throw __cryptoErrorFromHost(err);
                            });
                        }
                        function __requireKeyId(key) {
                            if (!key || !key.__keyId) throw new global.DOMException('Invalid CryptoKey handle', 'InvalidAccessError');
                            return key.__keyId;
                        }
                        global.crypto.subtle = {
                            digest: function(algorithm, data) {
                                return __cryptoCall('digest', {
                                    algorithm: __serializeCryptoAlg(algorithm),
                                    dataBase64: __uint8ToBase64(__toUint8(data))
                                }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                            },
                            generateKey: function(algorithm, extractable, keyUsages) {
                                return __cryptoCall('generateKey', {
                                    algorithm: __serializeCryptoAlg(algorithm),
                                    extractable: !!extractable,
                                    keyUsages: Array.isArray(keyUsages) ? keyUsages.slice() : []
                                }).then(function(res) {
                                    return (res && res.isKeyPair)
                                        ? { publicKey: res.publicKey, privateKey: res.privateKey }
                                        : (res && res.key);
                                });
                            },
                            importKey: function(format, keyData, algorithm, extractable, keyUsages) {
                                var fmt = String(format || '').toLowerCase();
                                var payload = {
                                    format: fmt,
                                    algorithm: __serializeCryptoAlg(algorithm),
                                    extractable: !!extractable,
                                    keyUsages: Array.isArray(keyUsages) ? keyUsages.slice() : []
                                };
                                if (fmt === 'jwk') payload.keyData = keyData;
                                else payload.keyDataBase64 = __uint8ToBase64(__toUint8(keyData));
                                return __cryptoCall('importKey', payload);
                            },
                            exportKey: function(format, key) {
                                try {
                                    var fmt = String(format || '').toLowerCase();
                                    return __cryptoCall('exportKey', { format: fmt, keyId: __requireKeyId(key) }).then(function(res) {
                                        return (fmt === 'jwk') ? (res && res.jwk) : __base64ToUint8((res && res.dataBase64) || '').buffer;
                                    });
                                } catch (e) { return Promise.reject(e); }
                            },
                            encrypt: function(algorithm, key, data) {
                                try {
                                    return __cryptoCall('encrypt', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        keyId: __requireKeyId(key),
                                        dataBase64: __uint8ToBase64(__toUint8(data))
                                    }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                                } catch (e) { return Promise.reject(e); }
                            },
                            decrypt: function(algorithm, key, data) {
                                try {
                                    return __cryptoCall('decrypt', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        keyId: __requireKeyId(key),
                                        dataBase64: __uint8ToBase64(__toUint8(data))
                                    }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                                } catch (e) { return Promise.reject(e); }
                            },
                            sign: function(algorithm, key, data) {
                                try {
                                    return __cryptoCall('sign', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        keyId: __requireKeyId(key),
                                        dataBase64: __uint8ToBase64(__toUint8(data))
                                    }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                                } catch (e) { return Promise.reject(e); }
                            },
                            verify: function(algorithm, key, signature, data) {
                                try {
                                    return __cryptoCall('verify', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        keyId: __requireKeyId(key),
                                        signatureBase64: __uint8ToBase64(__toUint8(signature)),
                                        dataBase64: __uint8ToBase64(__toUint8(data))
                                    }).then(function(res) { return !!(res && res.valid); });
                                } catch (e) { return Promise.reject(e); }
                            },
                            deriveBits: function(algorithm, baseKey, length) {
                                try {
                                    return __cryptoCall('deriveBits', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        baseKeyId: __requireKeyId(baseKey),
                                        length: Number(length || 256)
                                    }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                                } catch (e) { return Promise.reject(e); }
                            },
                            deriveKey: function(algorithm, baseKey, derivedKeyType, extractable, keyUsages) {
                                try {
                                    return __cryptoCall('deriveKey', {
                                        algorithm: __serializeCryptoAlg(algorithm),
                                        baseKeyId: __requireKeyId(baseKey),
                                        derivedKeyType: __serializeCryptoAlg(derivedKeyType),
                                        extractable: !!extractable,
                                        keyUsages: Array.isArray(keyUsages) ? keyUsages.slice() : []
                                    });
                                } catch (e) { return Promise.reject(e); }
                            },
                            wrapKey: function(format, key, wrappingKey, wrapAlgorithm) {
                                try {
                                    return __cryptoCall('wrapKey', {
                                        format: String(format || '').toLowerCase(),
                                        keyId: __requireKeyId(key),
                                        wrappingKeyId: __requireKeyId(wrappingKey),
                                        wrapAlgorithm: __serializeCryptoAlg(wrapAlgorithm)
                                    }).then(function(res) { return __base64ToUint8((res && res.dataBase64) || '').buffer; });
                                } catch (e) { return Promise.reject(e); }
                            },
                            unwrapKey: function(format, wrappedKey, unwrappingKey, unwrapAlgorithm, unwrappedKeyAlgorithm, extractable, keyUsages) {
                                try {
                                    return __cryptoCall('unwrapKey', {
                                        format: String(format || '').toLowerCase(),
                                        wrappedKeyBase64: __uint8ToBase64(__toUint8(wrappedKey)),
                                        unwrappingKeyId: __requireKeyId(unwrappingKey),
                                        unwrapAlgorithm: __serializeCryptoAlg(unwrapAlgorithm),
                                        unwrappedKeyAlgorithm: __serializeCryptoAlg(unwrappedKeyAlgorithm),
                                        extractable: !!extractable,
                                        keyUsages: Array.isArray(keyUsages) ? keyUsages.slice() : []
                                    });
                                } catch (e) { return Promise.reject(e); }
                            }
                        };
                    }

                    var __scTypedArrays = {
                        Int8Array: Int8Array,
                        Uint8Array: Uint8Array,
                        Uint8ClampedArray: Uint8ClampedArray,
                        Int16Array: Int16Array,
                        Uint16Array: Uint16Array,
                        Int32Array: Int32Array,
                        Uint32Array: Uint32Array,
                        Float32Array: Float32Array,
                        Float64Array: Float64Array
                    };
                    if (typeof BigInt64Array === 'function') __scTypedArrays.BigInt64Array = BigInt64Array;
                    if (typeof BigUint64Array === 'function') __scTypedArrays.BigUint64Array = BigUint64Array;

                    function __orionScEncode(root) {
                        var counts = new Map();
                        var stack = [root];
                        while (stack.length > 0) {
                            var cur = stack.pop();
                            if (cur === null || typeof cur !== 'object') continue;
                            var c = counts.get(cur) || 0;
                            counts.set(cur, c + 1);
                            if (c > 0) continue;
                            if (cur instanceof Map) {
                                cur.forEach(function(v, k) { stack.push(k); stack.push(v); });
                            } else if (cur instanceof Set) {
                                cur.forEach(function(v) { stack.push(v); });
                            } else if (Array.isArray(cur)) {
                                for (var i = 0; i < cur.length; i++) if (i in cur) stack.push(cur[i]);
                            } else if (!(cur instanceof Date || cur instanceof RegExp || cur instanceof ArrayBuffer ||
                                         ArrayBuffer.isView(cur) || (typeof global.Blob === 'function' && cur instanceof global.Blob) ||
                                         cur instanceof Error)) {
                                var ks = Object.keys(cur);
                                for (var j = 0; j < ks.length; j++) stack.push(cur[ks[j]]);
                            }
                        }
                        var ids = new Map();
                        var nextId = 1;
                        function enc(val) {
                            if (val === undefined) return { __orionScType: 'Undef' };
                            if (typeof val === 'number') {
                                if (Number.isNaN(val)) return { __orionScType: 'Num', v: 'NaN' };
                                if (val === Infinity) return { __orionScType: 'Num', v: 'Inf' };
                                if (val === -Infinity) return { __orionScType: 'Num', v: '-Inf' };
                                if (Object.is(val, -0)) return { __orionScType: 'Num', v: '-0' };
                                return val;
                            }
                            if (typeof val === 'bigint') return { __orionScType: 'BigInt', v: val.toString() };
                            if (typeof val === 'function' || typeof val === 'symbol') {
                                throw new global.DOMException('DataCloneError: Value could not be cloned', 'DataCloneError');
                            }
                            if (val === null || typeof val !== 'object') return val;

                            var shared = (counts.get(val) || 0) > 1;
                            if (shared && ids.has(val)) return { __orionScType: 'Ref', id: ids.get(val) };
                            var id = shared ? (nextId++) : undefined;
                            if (shared) ids.set(val, id);

                            if (val instanceof Date) {
                                var dObj = { __orionScType: 'Date', t: val.getTime() };
                                if (id !== undefined) dObj.id = id;
                                return dObj;
                            }
                            if (val instanceof RegExp) {
                                var rObj = { __orionScType: 'RegExp', s: val.source, f: val.flags };
                                if (id !== undefined) rObj.id = id;
                                return rObj;
                            }
                            if (val instanceof ArrayBuffer) {
                                var abObj = { __orionScType: 'ArrayBuffer', b64: __uint8ToBase64(new Uint8Array(val)) };
                                if (id !== undefined) abObj.id = id;
                                return abObj;
                            }
                            if (ArrayBuffer.isView(val)) {
                                var u8 = new Uint8Array(val.buffer, val.byteOffset, val.byteLength);
                                var kind = (val instanceof DataView) ? 'DataView' : ((val.constructor && val.constructor.name) || 'Uint8Array');
                                var taObj = { __orionScType: 'TypedArray', kind: kind, b64: __uint8ToBase64(u8) };
                                if (id !== undefined) taObj.id = id;
                                return taObj;
                            }
                            if (typeof global.Blob === 'function' && val instanceof global.Blob) {
                                var bObj = { __orionScType: 'Blob', type: val.type || '', b64: __uint8ToBase64(val._bytes || new Uint8Array(0)) };
                                if (id !== undefined) bObj.id = id;
                                return bObj;
                            }
                            if (val instanceof Error) {
                                var eObj = { __orionScType: 'Error', name: val.name || 'Error', message: val.message || '', stack: val.stack || '' };
                                if (id !== undefined) eObj.id = id;
                                return eObj;
                            }
                            if (val instanceof Map) {
                                var mEntries = [];
                                val.forEach(function(v, k) { mEntries.push([enc(k), enc(v)]); });
                                var mObj = { __orionScType: 'Map', entries: mEntries };
                                if (id !== undefined) mObj.id = id;
                                return mObj;
                            }
                            if (val instanceof Set) {
                                var sVals = [];
                                val.forEach(function(v) { sVals.push(enc(v)); });
                                var sObj = { __orionScType: 'Set', values: sVals };
                                if (id !== undefined) sObj.id = id;
                                return sObj;
                            }
                            if (Array.isArray(val)) {
                                var sparse = shared;
                                if (!sparse) {
                                    for (var ai = 0; ai < val.length; ai++) {
                                        if (!(ai in val)) { sparse = true; break; }
                                    }
                                }
                                if (!sparse) {
                                    var plainArr = new Array(val.length);
                                    for (var pi = 0; pi < val.length; pi++) plainArr[pi] = enc(val[pi]);
                                    return plainArr;
                                }
                                var aEntries = [];
                                Object.keys(val).forEach(function(k) { aEntries.push([k, enc(val[k])]); });
                                var aObj = { __orionScType: 'Array', len: val.length, entries: aEntries };
                                if (id !== undefined) aObj.id = id;
                                return aObj;
                            }
                            var keys = Object.keys(val);
                            if (shared || Object.prototype.hasOwnProperty.call(val, '__orionScType')) {
                                var oEntries = [];
                                for (var ok = 0; ok < keys.length; ok++) oEntries.push([keys[ok], enc(val[keys[ok]])]);
                                var wObj = { __orionScType: shared ? 'Obj' : 'EscapedObject', entries: oEntries };
                                if (id !== undefined) wObj.id = id;
                                return wObj;
                            }
                            var plainObj = {};
                            for (var pk = 0; pk < keys.length; pk++) {
                                plainObj[keys[pk]] = enc(val[keys[pk]]);
                            }
                            return plainObj;
                        }
                        return enc(root);
                    }

                    function __orionScDecode(wire) {
                        var table = Object.create(null);
                        function dec(node) {
                            if (node === null || typeof node !== 'object') return node;
                            if (Array.isArray(node)) {
                                var arr = new Array(node.length);
                                for (var i = 0; i < node.length; i++) arr[i] = dec(node[i]);
                                return arr;
                            }
                            var tag = node.__orionScType;
                            if (typeof tag !== 'string') {
                                var out = {};
                                var keys = Object.keys(node);
                                for (var k = 0; k < keys.length; k++) out[keys[k]] = dec(node[keys[k]]);
                                return out;
                            }
                            if (tag === 'Undef') return undefined;
                            if (tag === 'Ref') return table[node.id];
                            if (tag === 'Num') {
                                if (node.v === 'NaN') return NaN;
                                if (node.v === 'Inf') return Infinity;
                                if (node.v === '-Inf') return -Infinity;
                                if (node.v === '-0') return -0;
                                return Number(node.v);
                            }
                            if (tag === 'BigInt') return BigInt(node.v);
                            if (tag === 'Date') {
                                var d = new Date(node.t);
                                if (node.id !== undefined) table[node.id] = d;
                                return d;
                            }
                            if (tag === 'RegExp') {
                                var re = new RegExp(node.s, node.f || '');
                                if (node.id !== undefined) table[node.id] = re;
                                return re;
                            }
                            if (tag === 'ArrayBuffer') {
                                var ab = __base64ToUint8(node.b64).buffer;
                                if (node.id !== undefined) table[node.id] = ab;
                                return ab;
                            }
                            if (tag === 'TypedArray') {
                                var u8 = __base64ToUint8(node.b64);
                                var viewOut;
                                if (node.kind === 'DataView') {
                                    viewOut = new DataView(u8.buffer);
                                } else {
                                    var Ctor = __scTypedArrays[node.kind] || Uint8Array;
                                    viewOut = new Ctor(u8.buffer);
                                }
                                if (node.id !== undefined) table[node.id] = viewOut;
                                return viewOut;
                            }
                            if (tag === 'Blob') {
                                var bytes = __base64ToUint8(node.b64);
                                var blobOut = new global.Blob([bytes], { type: node.type || '' });
                                if (node.id !== undefined) table[node.id] = blobOut;
                                return blobOut;
                            }
                            if (tag === 'Error') {
                                var ErrCtor = (typeof global[node.name] === 'function') ? global[node.name] : Error;
                                var errOut = new ErrCtor(node.message || '');
                                if (node.stack) errOut.stack = node.stack;
                                if (node.id !== undefined) table[node.id] = errOut;
                                return errOut;
                            }
                            if (tag === 'Map') {
                                var mOut = new Map();
                                if (node.id !== undefined) table[node.id] = mOut;
                                var me = node.entries || [];
                                for (var mi = 0; mi < me.length; mi++) mOut.set(dec(me[mi][0]), dec(me[mi][1]));
                                return mOut;
                            }
                            if (tag === 'Set') {
                                var sOut = new Set();
                                if (node.id !== undefined) table[node.id] = sOut;
                                var sv = node.values || [];
                                for (var si = 0; si < sv.length; si++) sOut.add(dec(sv[si]));
                                return sOut;
                            }
                            if (tag === 'Array') {
                                var aOut = new Array(Number(node.len || 0));
                                if (node.id !== undefined) table[node.id] = aOut;
                                var ae = node.entries || [];
                                for (var ai = 0; ai < ae.length; ai++) aOut[ae[ai][0]] = dec(ae[ai][1]);
                                return aOut;
                            }
                            if (tag === 'Obj' || tag === 'EscapedObject') {
                                var oOut = {};
                                if (node.id !== undefined) table[node.id] = oOut;
                                var oe = node.entries || [];
                                for (var oi = 0; oi < oe.length; oi++) oOut[oe[oi][0]] = dec(oe[oi][1]);
                                return oOut;
                            }
                            return node;
                        }
                        return dec(wire);
                    }

                    if (typeof global.structuredClone === 'undefined') {
                        global.structuredClone = function(val) {
                            return __orionScDecode(__orionScEncode(val));
                        };
                    }
                    if (typeof global.AbortController === 'undefined') {
                        global.AbortSignal = function AbortSignal() {
                            this.aborted = false;
                            this.reason = undefined;
                            this.onabort = null;
                            this._listeners = [];
                        };
                        global.AbortSignal.prototype.addEventListener = function(t, fn, opts) {
                            if (t !== 'abort' || typeof fn !== 'function') return;
                            for (var i = 0; i < this._listeners.length; i++) {
                                if (this._listeners[i].fn === fn) return;
                            }
                            this._listeners.push({ fn: fn, once: !!(opts && opts.once) });
                        };
                        global.AbortSignal.prototype.removeEventListener = function(t, fn) {
                            if (t !== 'abort') return;
                            this._listeners = this._listeners.filter(function(x) { return x.fn !== fn; });
                        };
                        global.AbortSignal.prototype.throwIfAborted = function() {
                            if (this.aborted) throw (this.reason !== undefined ? this.reason : new global.DOMException('The operation was aborted.', 'AbortError'));
                        };
                        global.AbortController = function AbortController() {
                            this.signal = new global.AbortSignal();
                        };
                        global.AbortController.prototype.abort = function(reason) {
                            if (this.signal.aborted) return;
                            var sig = this.signal;
                            sig.aborted = true;
                            sig.reason = reason !== undefined ? reason : new global.DOMException('The operation was aborted.', 'AbortError');
                            var evt = { type: 'abort', target: sig, currentTarget: sig };
                            if (typeof sig.onabort === 'function') {
                                try { sig.onabort.call(sig, evt); } catch (_) {}
                            }
                            var snapshot = sig._listeners.slice();
                            sig._listeners = snapshot.filter(function(entry) { return !entry.once; });
                            snapshot.forEach(function(entry) {
                                try { entry.fn.call(sig, evt); } catch (_) {}
                            });
                        };
                        global.AbortSignal.abort = function(reason) {
                            var s = new global.AbortSignal();
                            s.aborted = true;
                            s.reason = reason !== undefined ? reason : new global.DOMException('The operation was aborted.', 'AbortError');
                            return s;
                        };
                        global.AbortSignal.timeout = function(ms) {
                            var ctrl = new global.AbortController();
                            global.setTimeout(function() {
                                ctrl.abort(new global.DOMException('The operation timed out.', 'TimeoutError'));
                            }, Math.max(0, Number(ms) || 0));
                            return ctrl.signal;
                        };
                        global.AbortSignal.any = function(signals) {
                            var ctrl = new global.AbortController();
                            (signals || []).forEach(function(sig) {
                                if (!sig) return;
                                if (sig.aborted) ctrl.abort(sig.reason);
                                else sig.addEventListener('abort', function() { ctrl.abort(sig.reason); });
                            });
                            return ctrl.signal;
                        };
                    }
                    if (typeof global.URLSearchParams === 'undefined') {
                        global.URLSearchParams = function URLSearchParams(init) {
                            Object.defineProperty(this, '_entries', {
                                value: [],
                                writable: true,
                                enumerable: false,
                                configurable: true
                            });
                            Object.defineProperty(this, '_onChange', {
                                value: null,
                                writable: true,
                                enumerable: false,
                                configurable: true
                            });
                            if (typeof init === 'string') {
                                var q = init.replace(/^\?/, '');
                                if (q) {
                                    var pairs = q.split('&');
                                    for (var pi = 0; pi < pairs.length; pi++) {
                                        var pair = pairs[pi];
                                        if (!pair) continue;
                                        var eq = pair.indexOf('=');
                                        var k = eq >= 0 ? decodeURIComponent(pair.slice(0, eq).replace(/\+/g, ' ')) : decodeURIComponent(pair.replace(/\+/g, ' '));
                                        var v = eq >= 0 ? decodeURIComponent(pair.slice(eq + 1).replace(/\+/g, ' ')) : '';
                                        this._entries.push([k, v]);
                                    }
                                }
                            } else if (init instanceof global.URLSearchParams) {
                                for (var si = 0; si < init._entries.length; si++) {
                                    this._entries.push([init._entries[si][0], init._entries[si][1]]);
                                }
                            } else if (Array.isArray(init)) {
                                for (var ai = 0; ai < init.length; ai++) {
                                    var item = init[ai];
                                    if (!item || typeof item !== 'object') {
                                        throw new TypeError("Failed to construct 'URLSearchParams': The provided value cannot be converted to a sequence.");
                                    }
                                    var arrItem = Array.isArray(item) ? item : Array.from(item);
                                    if (arrItem.length !== 2) {
                                        throw new TypeError("Failed to construct 'URLSearchParams': Each pair must contain 2 elements.");
                                    }
                                    this._entries.push([String(arrItem[0]), String(arrItem[1])]);
                                }
                            } else if (init && typeof init === 'object') {
                                if (typeof Symbol === 'function' && Symbol.iterator && typeof init[Symbol.iterator] === 'function') {
                                    var iter = init[Symbol.iterator]();
                                    var step;
                                    while (!(step = iter.next()).done) {
                                        var pairVal = Array.isArray(step.value) ? step.value : Array.from(step.value);
                                        if (pairVal.length !== 2) {
                                            throw new TypeError("Failed to construct 'URLSearchParams': Each pair must contain 2 elements.");
                                        }
                                        this._entries.push([String(pairVal[0]), String(pairVal[1])]);
                                    }
                                } else {
                                    var ownKeys = Object.keys(init);
                                    for (var ki = 0; ki < ownKeys.length; ki++) {
                                        var keyName = ownKeys[ki];
                                        this._entries.push([keyName, String(init[keyName])]);
                                    }
                                }
                            }
                        };
                        global.URLSearchParams.prototype._notify = function() {
                            if (typeof this._onChange === 'function') {
                                try { this._onChange(this.toString()); } catch (_) {}
                            }
                        };
                        global.URLSearchParams.prototype.get = function(k) {
                            var target = String(k);
                            for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === target) return this._entries[i][1];
                            return null;
                        };
                        global.URLSearchParams.prototype.getAll = function(k) {
                            var target = String(k);
                            var out = [];
                            for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === target) out.push(this._entries[i][1]);
                            return out;
                        };
                        global.URLSearchParams.prototype.has = function(k, v) {
                            var target = String(k);
                            var hasValFilter = v !== undefined;
                            var valFilter = hasValFilter ? String(v) : '';
                            for (var i = 0; i < this._entries.length; i++) {
                                if (this._entries[i][0] === target && (!hasValFilter || this._entries[i][1] === valFilter)) return true;
                            }
                            return false;
                        };
                        global.URLSearchParams.prototype.set = function(k, v) {
                            var key = String(k), val = String(v);
                            var inserted = false;
                            var next = [];
                            for (var i = 0; i < this._entries.length; i++) {
                                if (this._entries[i][0] === key) {
                                    if (!inserted) {
                                        next.push([key, val]);
                                        inserted = true;
                                    }
                                } else {
                                    next.push(this._entries[i]);
                                }
                            }
                            if (!inserted) next.push([key, val]);
                            this._entries = next;
                            this._notify();
                        };
                        global.URLSearchParams.prototype.append = function(k, v) {
                            this._entries.push([String(k), String(v)]);
                            this._notify();
                        };
                        global.URLSearchParams.prototype.delete = function(k, v) {
                            var target = String(k);
                            var hasValFilter = v !== undefined;
                            var valFilter = hasValFilter ? String(v) : '';
                            this._entries = this._entries.filter(function(e) {
                                return e[0] !== target || (hasValFilter && e[1] !== valFilter);
                            });
                            this._notify();
                        };
                        global.URLSearchParams.prototype.sort = function() {
                            this._entries.sort(function(a, b) {
                                return a[0] < b[0] ? -1 : (a[0] > b[0] ? 1 : 0);
                            });
                            this._notify();
                        };
                        global.URLSearchParams.prototype.forEach = function(fn, thisArg) {
                            var snap = this._entries.slice();
                            for (var i = 0; i < snap.length; i++) fn.call(thisArg, snap[i][1], snap[i][0], this);
                        };
                        global.URLSearchParams.prototype.entries = function() {
                            var list = this._entries.map(function(e) { return [e[0], e[1]]; });
                            var idx = 0;
                            var it = {
                                next: function() {
                                    return idx < list.length ? { value: list[idx++], done: false } : { value: undefined, done: true };
                                }
                            };
                            if (typeof Symbol === 'function' && Symbol.iterator) {
                                it[Symbol.iterator] = function() { return it; };
                            }
                            return it;
                        };
                        global.URLSearchParams.prototype.keys = function() {
                            var list = this._entries.map(function(e) { return e[0]; });
                            var idx = 0;
                            var it = {
                                next: function() {
                                    return idx < list.length ? { value: list[idx++], done: false } : { value: undefined, done: true };
                                }
                            };
                            if (typeof Symbol === 'function' && Symbol.iterator) {
                                it[Symbol.iterator] = function() { return it; };
                            }
                            return it;
                        };
                        global.URLSearchParams.prototype.values = function() {
                            var list = this._entries.map(function(e) { return e[1]; });
                            var idx = 0;
                            var it = {
                                next: function() {
                                    return idx < list.length ? { value: list[idx++], done: false } : { value: undefined, done: true };
                                }
                            };
                            if (typeof Symbol === 'function' && Symbol.iterator) {
                                it[Symbol.iterator] = function() { return it; };
                            }
                            return it;
                        };
                        if (typeof Symbol === 'function' && Symbol.iterator) {
                            global.URLSearchParams.prototype[Symbol.iterator] = global.URLSearchParams.prototype.entries;
                        }
                        Object.defineProperty(global.URLSearchParams.prototype, 'size', {
                            get: function() { return this._entries.length; }
                        });
                        global.URLSearchParams.prototype.toString = function() {
                            return this._entries.map(function(e) { return encodeURIComponent(e[0]) + '=' + encodeURIComponent(e[1]); }).join('&');
                        };
                    }
                    if (typeof global.URL === 'undefined') {
                        function __normalizeUrlPath(pathStr) {
                            var s = String(pathStr || '/');
                            if (s.charAt(0) !== '/') s = '/' + s;
                            var trailingSlash = s.length > 1 && s.charAt(s.length - 1) === '/';
                            var parts = s.split('/');
                            var out = [];
                            for (var i = 0; i < parts.length; i++) {
                                var seg = parts[i];
                                if (!seg || seg === '.') continue;
                                if (seg === '..') {
                                    if (out.length > 0) out.pop();
                                    trailingSlash = true;
                                } else {
                                    trailingSlash = (i === parts.length - 1 && s.charAt(s.length - 1) === '/');
                                    out.push(seg);
                                }
                            }
                            if (parts.length > 0 && parts[parts.length - 1] === '.') trailingSlash = true;
                            var joined = '/' + out.join('/');
                            if (trailingSlash && joined.length > 1 && joined.charAt(joined.length - 1) !== '/') {
                                joined += '/';
                            }
                            return joined;
                        }
                        global.URL = function URL(url, base) {
                            if (arguments.length === 0 || (url === undefined && base === undefined)) {
                                throw new TypeError('Failed to construct URL: 1 argument required');
                            }
                            var selfUrl = this;
                            function applyRaw(inputVal, baseVal) {
                                var raw = String(inputVal);
                                if (baseVal !== undefined && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(raw)) {
                                    var b = baseVal instanceof global.URL ? baseVal : new global.URL(String(baseVal));
                                    if (raw === '') {
                                        raw = b.href;
                                    } else if (raw.charAt(0) === '#') {
                                        raw = (b.origin !== 'null' ? b.origin : (b.protocol)) + b._pathname + b._search + raw;
                                    } else if (raw.charAt(0) === '?') {
                                        raw = (b.origin !== 'null' ? b.origin : (b.protocol)) + b._pathname + raw;
                                    } else if (raw.indexOf('//') === 0) {
                                        raw = b.protocol + raw;
                                    } else if (b.origin === 'null') {
                                        throw new TypeError('Invalid base URL: ' + b.href);
                                    } else {
                                        var resolvedPath = raw.charAt(0) === '/'
                                            ? raw
                                            : (b._pathname.replace(/[^\/]*$/, '') + raw);
                                        raw = b.origin + __normalizeUrlPath(resolvedPath);
                                    }
                                }
                                var hm = /^([a-zA-Z][a-zA-Z0-9+.-]*:)\/\/([^\/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
                                if (hm) {
                                    selfUrl.protocol = hm[1].toLowerCase();
                                    var authority = hm[2] || '';
                                    var atIdx = authority.lastIndexOf('@');
                                    var hostPart = authority;
                                    selfUrl.username = '';
                                    selfUrl.password = '';
                                    if (atIdx !== -1) {
                                        var creds = authority.slice(0, atIdx);
                                        hostPart = authority.slice(atIdx + 1);
                                        var cp = creds.indexOf(':');
                                        if (cp !== -1) {
                                            selfUrl.username = creds.slice(0, cp);
                                            selfUrl.password = creds.slice(cp + 1);
                                        } else {
                                            selfUrl.username = creds;
                                        }
                                    }
                                    selfUrl.host = hostPart;
                                    var hp = hostPart.split(':');
                                    selfUrl.hostname = (hostPart.charAt(0) === '[')
                                        ? hostPart.replace(/:\d+$/, '').toLowerCase()
                                        : hp[0].toLowerCase();
                                    selfUrl.port = (hostPart.charAt(0) === '[')
                                        ? ((hostPart.match(/\]:(\d+)$/) || [])[1] || '')
                                        : (hp[1] || '');
                                    selfUrl.origin = selfUrl.protocol + '//' + selfUrl.host;
                                    selfUrl._pathname = __normalizeUrlPath(hm[3] || '/');
                                    selfUrl._search = hm[4] || '';
                                    selfUrl._hash = hm[5] || '';
                                    selfUrl._opaque = false;
                                    return;
                                }
                                var om = /^([a-zA-Z][a-zA-Z0-9+.-]*:)([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
                                if (!om) throw new TypeError('Invalid URL: ' + raw);
                                selfUrl.protocol = om[1].toLowerCase();
                                selfUrl.username = '';
                                selfUrl.password = '';
                                selfUrl.host = '';
                                selfUrl.hostname = '';
                                selfUrl.port = '';
                                selfUrl.origin = 'null';
                                selfUrl._pathname = om[2] || '';
                                selfUrl._search = om[3] || '';
                                selfUrl._hash = om[4] || '';
                                selfUrl._opaque = true;
                            }
                            applyRaw(url, base);
                            this._searchParams = new global.URLSearchParams(this._search);
                            var syncing = false;
                            this._searchParams._onChange = function(serialized) {
                                if (syncing) return;
                                selfUrl._search = serialized ? ('?' + serialized) : '';
                            };
                            Object.defineProperties(this, {
                                pathname: {
                                    enumerable: true,
                                    get: function() { return selfUrl._pathname; },
                                    set: function(v) {
                                        if (selfUrl._opaque) return;
                                        var s = String(v || '');
                                        selfUrl._pathname = __normalizeUrlPath(s);
                                    }
                                },
                                search: {
                                    enumerable: true,
                                    get: function() { return selfUrl._search; },
                                    set: function(v) {
                                        var s = String(v || '');
                                        selfUrl._search = (!s || s === '?') ? '' : (s.charAt(0) === '?' ? s : ('?' + s));
                                        syncing = true;
                                        try {
                                            var reparsed = new global.URLSearchParams(selfUrl._search);
                                            selfUrl._searchParams._entries = reparsed._entries;
                                        } finally {
                                            syncing = false;
                                        }
                                    }
                                },
                                hash: {
                                    enumerable: true,
                                    get: function() { return selfUrl._hash; },
                                    set: function(v) {
                                        var s = String(v || '');
                                        selfUrl._hash = (!s || s === '#') ? '' : (s.charAt(0) === '#' ? s : ('#' + s));
                                    }
                                },
                                searchParams: {
                                    enumerable: true,
                                    get: function() { return selfUrl._searchParams; }
                                },
                                href: {
                                    enumerable: true,
                                    get: function() {
                                        if (selfUrl._opaque) {
                                            return selfUrl.protocol + selfUrl._pathname + selfUrl._search + selfUrl._hash;
                                        }
                                        var auth = '';
                                        if (selfUrl.username || selfUrl.password) {
                                            auth = selfUrl.username + (selfUrl.password ? (':' + selfUrl.password) : '') + '@';
                                        }
                                        return selfUrl.protocol + '//' + auth + selfUrl.host + selfUrl._pathname + selfUrl._search + selfUrl._hash;
                                    },
                                    set: function(v) {
                                        applyRaw(v, undefined);
                                        syncing = true;
                                        try {
                                            var reparsed = new global.URLSearchParams(selfUrl._search);
                                            selfUrl._searchParams._entries = reparsed._entries;
                                        } finally {
                                            syncing = false;
                                        }
                                    }
                                }
                            });
                        };
                        global.URL.prototype.toString = function() { return this.href; };
                        global.URL.prototype.toJSON = function() { return this.href; };
                        global.URL.canParse = function(url, base) {
                            try { new global.URL(url, base); return true; } catch (_) { return false; }
                        };
                        global.URL.parse = function(url, base) {
                            try { return new global.URL(url, base); } catch (_) { return null; }
                        };
                    }

                    // ServiceWorkerGlobalScope & Fetch API primitives required by MV3 adblockers
                    var __swScriptPath = 'background.js';
                    try {
                        var __parsedManifest = JSON.parse(__manifestJson);
                        if (__parsedManifest && __parsedManifest.background && __parsedManifest.background.service_worker) {
                            __swScriptPath = String(__parsedManifest.background.service_worker).replace(/^\/+/, '') || 'background.js';
                        }
                    } catch (_) {}

                    if (typeof global.Event === 'undefined') {
                        global.Event = function Event(type, opts) {
                            this.type = String(type || '');
                            this.bubbles = !!(opts && opts.bubbles);
                            this.cancelable = !!(opts && opts.cancelable);
                            this.defaultPrevented = false;
                            this.timeStamp = Date.now();
                        };
                        global.Event.prototype.preventDefault = function() { if (this.cancelable) this.defaultPrevented = true; };
                        global.Event.prototype.stopPropagation = function() {};
                        global.Event.prototype.stopImmediatePropagation = function() {};
                    }
                    if (typeof global.CustomEvent === 'undefined') {
                        global.CustomEvent = function CustomEvent(type, opts) {
                            global.Event.call(this, type, opts);
                            this.detail = opts && opts.detail !== undefined ? opts.detail : null;
                        };
                        global.CustomEvent.prototype = Object.create(global.Event.prototype);
                        global.CustomEvent.prototype.constructor = global.CustomEvent;
                    }
                    if (typeof global.EventTarget === 'undefined') {
                        global.EventTarget = function EventTarget() {
                            this.__listeners = {};
                        };
                        global.EventTarget.prototype.addEventListener = function(type, fn) {
                            if (typeof fn !== 'function') return;
                            this.__listeners = this.__listeners || {};
                            var list = this.__listeners[type] || (this.__listeners[type] = []);
                            if (list.indexOf(fn) === -1) list.push(fn);
                        };
                        global.EventTarget.prototype.removeEventListener = function(type, fn) {
                            if (!this.__listeners || !this.__listeners[type]) return;
                            var idx = this.__listeners[type].indexOf(fn);
                            if (idx !== -1) this.__listeners[type].splice(idx, 1);
                        };
                        global.EventTarget.prototype.dispatchEvent = function(evt) {
                            if (!evt || !this.__listeners || !this.__listeners[evt.type]) return true;
                            var list = this.__listeners[evt.type].slice();
                            for (var i = 0; i < list.length; i++) {
                                try { list[i].call(this, evt); } catch (_) {}
                            }
                            return !evt.defaultPrevented;
                        };
                    }
                    if (typeof global.DOMException === 'undefined') {
                        var __domExceptionCodes = {
                            IndexSizeError: 1,
                            HierarchyRequestError: 3,
                            WrongDocumentError: 4,
                            InvalidCharacterError: 5,
                            NoModificationAllowedError: 7,
                            NotFoundError: 8,
                            NotSupportedError: 9,
                            InUseAttributeError: 10,
                            InvalidStateError: 11,
                            SyntaxError: 12,
                            InvalidModificationError: 13,
                            NamespaceError: 14,
                            InvalidAccessError: 15,
                            TypeMismatchError: 17,
                            SecurityError: 18,
                            NetworkError: 19,
                            AbortError: 20,
                            URLMismatchError: 21,
                            QuotaExceededError: 22,
                            TimeoutError: 23,
                            InvalidNodeTypeError: 24,
                            DataCloneError: 25
                        };
                        global.DOMException = function DOMException(message, name) {
                            this.message = message !== undefined ? String(message) : '';
                            this.name = name !== undefined ? String(name) : 'Error';
                            this.code = __domExceptionCodes[this.name] || 0;
                            if (typeof Error.captureStackTrace === 'function') {
                                Error.captureStackTrace(this, global.DOMException);
                            } else {
                                var captured = new Error(this.message);
                                captured.name = this.name;
                                this.stack = captured.stack || '';
                            }
                        };
                        global.DOMException.prototype = Object.create(Error.prototype);
                        global.DOMException.prototype.constructor = global.DOMException;
                        global.DOMException.prototype.name = 'DOMException';
                        global.DOMException.ABORT_ERR = 20;
                        global.DOMException.TIMEOUT_ERR = 23;
                    }

                    if (typeof global.location === 'undefined') {
                        var __workerHref = 'chrome-extension://' + extId + '/' + __swScriptPath;
                        global.location = {
                            protocol: 'chrome-extension:',
                            host: extId,
                            hostname: extId,
                            port: '',
                            origin: 'chrome-extension://' + extId,
                            pathname: '/' + __swScriptPath,
                            search: '',
                            hash: '',
                            href: __workerHref,
                            toString: function() { return __workerHref; }
                        };
                    }
                    if (typeof global.navigator === 'undefined') {
                        global.navigator = {
                            userAgent: 'Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36',
                            language: 'en-US',
                            languages: ['en-US', 'en'],
                            onLine: true,
                            platform: 'Linux armv8l',
                            hardwareConcurrency: 4,
                            maxTouchPoints: 5,
                            vendor: 'Google Inc.',
                            userAgentData: {
                                brands: [{ brand: 'Chromium', version: '134' }, { brand: 'Google Chrome', version: '134' }],
                                mobile: true,
                                platform: 'Android',
                                getHighEntropyValues: function(hints) {
                                    var req = Array.isArray(hints) ? hints : [];
                                    var full = {
                                        brands: [{ brand: 'Chromium', version: '134' }, { brand: 'Google Chrome', version: '134' }],
                                        mobile: true,
                                        platform: 'Android',
                                        architecture: 'arm',
                                        bitness: '64',
                                        fullVersionList: [
                                            { brand: 'Chromium', version: '134.0.6998.89' },
                                            { brand: 'Google Chrome', version: '134.0.6998.89' }
                                        ],
                                        model: 'Android',
                                        platformVersion: '14.0.0',
                                        uaFullVersion: '134.0.6998.89',
                                        wow64: false,
                                        formFactors: ['Mobile']
                                    };
                                    var out = { brands: full.brands, mobile: full.mobile, platform: full.platform };
                                    for (var hi = 0; hi < req.length; hi++) {
                                        var hk = String(req[hi]);
                                        if (Object.prototype.hasOwnProperty.call(full, hk)) {
                                            out[hk] = full[hk];
                                        }
                                    }
                                    return Promise.resolve(out);
                                },
                                toJSON: function() {
                                    return { brands: this.brands, mobile: this.mobile, platform: this.platform };
                                }
                            }
                        };
                    }
                    if (typeof global.skipWaiting === 'undefined') {
                        global.skipWaiting = function() { return Promise.resolve(); };
                    }
                    if (typeof global.registration === 'undefined') {
                        var __scope = 'chrome-extension://' + extId + '/';
                        global.registration = {
                            scope: __scope,
                            installing: null,
                            waiting: null,
                            active: { state: 'activated', scriptURL: global.location.href },
                            update: function() { return Promise.resolve(); },
                            unregister: function() { return Promise.resolve(true); },
                            addEventListener: function() {},
                            removeEventListener: function() {}
                        };
                    }
                    if (typeof global.clients === 'undefined') {
                        function __toWindowClient(contextInfo) {
                            if (!contextInfo) return null;
                            var clientId = String(contextInfo.contextId || contextInfo.documentId || '');
                            if (!clientId) return null;
                            var contextTabId = Number(contextInfo.tabId);
                            var client = {
                                id: clientId,
                                url: String(contextInfo.documentUrl || ''),
                                type: 'window',
                                frameType: Number(contextInfo.frameId) === 0 ? 'top-level' : 'nested',
                                visibilityState: contextInfo.focused ? 'visible' : 'hidden',
                                focused: !!contextInfo.focused,
                                postMessage: function(message) {
                                    return __callHost('runtime.postMessageToContext', [clientId, message]);
                                },
                                focus: function() {
                                    if (!isFinite(contextTabId) || contextTabId < 0) {
                                        return Promise.reject(new DOMException('This extension client cannot be focused by tab ID.', 'NotSupportedError'));
                                    }
                                    return __callHost('tabs.update', [contextTabId, { active: true }]).then(function() { return client; });
                                },
                                navigate: function(url) {
                                    if (!isFinite(contextTabId) || contextTabId < 0) {
                                        return Promise.reject(new DOMException('This extension client cannot be navigated by tab ID.', 'NotSupportedError'));
                                    }
                                    return __callHost('tabs.update', [contextTabId, { url: String(url || '') }]).then(function() {
                                        client.url = String(url || '');
                                        return client;
                                    });
                                }
                            };
                            return client;
                        }
                        function __clientContextFilter(options) {
                            var type = options && options.type ? String(options.type) : 'window';
                            if (type !== 'window' && type !== 'all') return null;
                            return { contextTypes: ['TAB', 'POPUP', 'OPTIONS', 'SIDE_PANEL', 'DEVELOPER_TOOLS', 'OFFSCREEN_DOCUMENT'] };
                        }
                        global.clients = {
                            matchAll: function(options) {
                                var filter = __clientContextFilter(options || {});
                                if (filter === null) return Promise.resolve([]);
                                return global.chrome.runtime.getContexts(filter).then(function(contexts) {
                                    return (contexts || []).map(__toWindowClient).filter(function(client) { return !!client; });
                                });
                            },
                            get: function(clientId) {
                                var id = String(clientId || '');
                                if (!id) return Promise.resolve(undefined);
                                return global.chrome.runtime.getContexts({ contextIds: [id] }).then(function(contexts) {
                                    return contexts && contexts.length ? __toWindowClient(contexts[0]) : undefined;
                                });
                            },
                            claim: function() { return Promise.resolve(); },
                            openWindow: function(url) {
                                return global.chrome.tabs.create({ url: String(url || ''), active: true }).then(function(tab) {
                                    return __toWindowClient({
                                        contextId: String(tab && tab.id !== undefined ? tab.id : ''),
                                        documentUrl: tab && tab.url ? tab.url : String(url || ''),
                                        tabId: tab && tab.id !== undefined ? tab.id : -1,
                                        frameId: 0
                                    });
                                });
                            }
                        };
                    }
                    if (typeof global.dispatchEvent === 'undefined') {
                        global.dispatchEvent = function(evt) {
                            if (!evt || !evt.type) return true;
                            var list = (__workerListeners[evt.type] || []).slice();
                            for (var i = 0; i < list.length; i++) {
                                try { list[i](evt); } catch (e) { console.error(e); }
                            }
                            return !evt.defaultPrevented;
                        };
                    }

                    if (typeof global.Headers === 'undefined') {
                        global.Headers = function Headers(init) {
                            this._map = {};
                            if (init instanceof global.Headers) {
                                var selfH = this;
                                init.forEach(function(v, k) { selfH.append(k, v); });
                            } else if (Array.isArray(init)) {
                                for (var i = 0; i < init.length; i++) {
                                    if (init[i] && init[i].length >= 2) this.append(init[i][0], init[i][1]);
                                }
                            } else if (init && typeof init === 'object') {
                                for (var k in init) {
                                    if (Object.prototype.hasOwnProperty.call(init, k)) this.set(k, init[k]);
                                }
                            }
                        };
                        global.Headers.prototype.get = function(name) {
                            var key = String(name).toLowerCase();
                            return Object.prototype.hasOwnProperty.call(this._map, key) ? this._map[key] : null;
                        };
                        global.Headers.prototype.has = function(name) {
                            return Object.prototype.hasOwnProperty.call(this._map, String(name).toLowerCase());
                        };
                        global.Headers.prototype.set = function(name, value) {
                            this._map[String(name).toLowerCase()] = String(value);
                        };
                        global.Headers.prototype.append = function(name, value) {
                            var key = String(name).toLowerCase();
                            this._map[key] = Object.prototype.hasOwnProperty.call(this._map, key) ? (this._map[key] + ', ' + String(value)) : String(value);
                        };
                        global.Headers.prototype.delete = function(name) {
                            delete this._map[String(name).toLowerCase()];
                        };
                        global.Headers.prototype.forEach = function(fn, thisArg) {
                            for (var k in this._map) {
                                if (Object.prototype.hasOwnProperty.call(this._map, k)) fn.call(thisArg, this._map[k], k, this);
                            }
                        };
                        global.Headers.prototype.entries = function() {
                            var arr = [];
                            for (var k in this._map) if (Object.prototype.hasOwnProperty.call(this._map, k)) arr.push([k, this._map[k]]);
                            return arr[Symbol.iterator]();
                        };
                        global.Headers.prototype.keys = function() {
                            return Object.keys(this._map)[Symbol.iterator]();
                        };
                        global.Headers.prototype.values = function() {
                            var arr = [];
                            for (var k in this._map) if (Object.prototype.hasOwnProperty.call(this._map, k)) arr.push(this._map[k]);
                            return arr[Symbol.iterator]();
                        };
                        global.Headers.prototype.getSetCookie = function() {
                            if (Array.isArray(this._setCookies)) return this._setCookies.slice();
                            var v = this.get('set-cookie');
                            return v ? [v] : [];
                        };
                        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
                            global.Headers.prototype[Symbol.iterator] = global.Headers.prototype.entries;
                        }
                    }

                    // Web Streams API (ReadableStream, WritableStream, TransformStream) + Compression
                    if (typeof global.ByteLengthQueuingStrategy === 'undefined') {
                        global.ByteLengthQueuingStrategy = function ByteLengthQueuingStrategy(init) {
                            this.highWaterMark = init && init.highWaterMark !== undefined ? Number(init.highWaterMark) : 0;
                            this.size = function(chunk) { return chunk && chunk.byteLength !== undefined ? chunk.byteLength : 1; };
                        };
                    }
                    if (typeof global.CountQueuingStrategy === 'undefined') {
                        global.CountQueuingStrategy = function CountQueuingStrategy(init) {
                            this.highWaterMark = init && init.highWaterMark !== undefined ? Number(init.highWaterMark) : 0;
                            this.size = function() { return 1; };
                        };
                    }
                    if (typeof global.ReadableStream === 'undefined') {
                        global.ReadableStream = function ReadableStream(underlyingSource) {
                            var src = underlyingSource || {};
                            this._chunks = [];
                            this._readQueue = [];
                            this._closed = false;
                            this._errored = false;
                            this._error = undefined;
                            this._locked = false;
                            this._pull = typeof src.pull === 'function' ? src.pull.bind(src) : null;
                            this._cancel = typeof src.cancel === 'function' ? src.cancel.bind(src) : null;
                            var selfStream = this;
                            var controller = {
                                get desiredSize() { return Math.max(0, 1 - selfStream._chunks.length); },
                                enqueue: function(chunk) {
                                    if (selfStream._closed || selfStream._errored) return;
                                    if (selfStream._readQueue.length > 0) {
                                        var next = selfStream._readQueue.shift();
                                        next.resolve({ value: chunk, done: false });
                                    } else {
                                        selfStream._chunks.push(chunk);
                                    }
                                },
                                close: function() {
                                    if (selfStream._closed) return;
                                    selfStream._closed = true;
                                    while (selfStream._readQueue.length > 0) {
                                        selfStream._readQueue.shift().resolve({ value: undefined, done: true });
                                    }
                                },
                                error: function(e) {
                                    if (selfStream._closed || selfStream._errored) return;
                                    selfStream._errored = true;
                                    selfStream._error = e;
                                    while (selfStream._readQueue.length > 0) {
                                        selfStream._readQueue.shift().reject(e);
                                    }
                                }
                            };
                            this._controller = controller;
                            if (typeof src.start === 'function') {
                                try {
                                    var startRes = src.start(controller);
                                    if (startRes && typeof startRes.then === 'function') {
                                        startRes.then(null, function(err) { controller.error(err); });
                                    }
                                } catch (e) {
                                    controller.error(e);
                                }
                            }
                        };
                        Object.defineProperty(global.ReadableStream.prototype, 'locked', {
                            get: function() { return !!this._locked; }
                        });
                        global.ReadableStream.prototype._readNext = function() {
                            var selfStream = this;
                            if (this._chunks.length > 0) {
                                return Promise.resolve({ value: this._chunks.shift(), done: false });
                            }
                            if (this._errored) return Promise.reject(this._error);
                            if (this._closed) return Promise.resolve({ value: undefined, done: true });
                            var p = new Promise(function(resolve, reject) {
                                selfStream._readQueue.push({ resolve: resolve, reject: reject });
                            });
                            if (this._pull) {
                                Promise.resolve().then(function() {
                                    if (selfStream._closed || selfStream._errored) return;
                                    try {
                                        var r = selfStream._pull(selfStream._controller);
                                        if (r && typeof r.then === 'function') {
                                            r.then(null, function(e) { selfStream._controller.error(e); });
                                        }
                                    } catch (e) {
                                        selfStream._controller.error(e);
                                    }
                                });
                            }
                            return p;
                        };
                        global.ReadableStream.prototype.getReader = function() {
                            if (this._locked) throw new TypeError('ReadableStream is locked');
                            var selfStream = this;
                            this._locked = true;
                            return {
                                read: function() { return selfStream._readNext(); },
                                cancel: function(reason) { return selfStream.cancel(reason); },
                                releaseLock: function() { selfStream._locked = false; },
                                closed: new Promise(function(res, rej) {
                                    var check = function() {
                                        if (selfStream._closed) res();
                                        else if (selfStream._errored) rej(selfStream._error);
                                        else global.setTimeout(check, 5);
                                    };
                                    if (selfStream._closed) res();
                                    else if (selfStream._errored) rej(selfStream._error);
                                    else Promise.resolve().then(function() { if (selfStream._closed) res(); else if (selfStream._errored) rej(selfStream._error); });
                                })
                            };
                        };
                        global.ReadableStream.prototype.cancel = function(reason) {
                            this._closed = true;
                            while (this._readQueue.length > 0) {
                                this._readQueue.shift().resolve({ value: undefined, done: true });
                            }
                            if (this._cancel) {
                                try { return Promise.resolve(this._cancel(reason)); }
                                catch (e) { return Promise.reject(e); }
                            }
                            return Promise.resolve();
                        };
                        global.ReadableStream.prototype.pipeThrough = function(transform) {
                            if (!transform || !transform.writable || !transform.readable) {
                                throw new TypeError('Invalid TransformStream passed to pipeThrough');
                            }
                            this.pipeTo(transform.writable).then(null, function() {});
                            return transform.readable;
                        };
                        global.ReadableStream.prototype.pipeTo = function(dest) {
                            var reader = this.getReader();
                            var writer = dest.getWriter();
                            function pump() {
                                return reader.read().then(function(step) {
                                    if (step.done) {
                                        reader.releaseLock();
                                        return writer.close().then(function() { writer.releaseLock(); });
                                    }
                                    return writer.write(step.value).then(pump);
                                }, function(err) {
                                    reader.releaseLock();
                                    return writer.abort(err).then(function() {
                                        writer.releaseLock();
                                        throw err;
                                    });
                                });
                            }
                            return pump();
                        };
                        global.ReadableStream.prototype.tee = function() {
                            var reader = this.getReader();
                            var c1 = null, c2 = null, reading = false, doneFlag = false;
                            function pullBoth() {
                                if (reading || doneFlag) return;
                                reading = true;
                                reader.read().then(function(res) {
                                    reading = false;
                                    if (res.done) {
                                        doneFlag = true;
                                        if (c1) c1.close();
                                        if (c2) c2.close();
                                        reader.releaseLock();
                                        return;
                                    }
                                    if (c1) c1.enqueue(res.value);
                                    if (c2) c2.enqueue(res.value);
                                }, function(err) {
                                    reading = false;
                                    if (c1) c1.error(err);
                                    if (c2) c2.error(err);
                                    reader.releaseLock();
                                });
                            }
                            return [
                                new global.ReadableStream({ start: function(c) { c1 = c; }, pull: pullBoth }),
                                new global.ReadableStream({ start: function(c) { c2 = c; }, pull: pullBoth })
                            ];
                        };
                        if (typeof Symbol !== 'undefined' && Symbol.asyncIterator) {
                            global.ReadableStream.prototype[Symbol.asyncIterator] = function() {
                                var r = this.getReader();
                                return {
                                    next: function() { return r.read(); },
                                    return: function() { r.releaseLock(); return Promise.resolve({ done: true, value: undefined }); }
                                };
                            };
                        }
                    }

                    if (typeof global.WritableStream === 'undefined') {
                        global.WritableStream = function WritableStream(underlyingSink) {
                            var sink = underlyingSink || {};
                            this._locked = false;
                            this._closed = false;
                            this._write = typeof sink.write === 'function' ? sink.write.bind(sink) : function() {};
                            this._close = typeof sink.close === 'function' ? sink.close.bind(sink) : function() {};
                            this._abort = typeof sink.abort === 'function' ? sink.abort.bind(sink) : function() {};
                            this._controller = { error: function() {} };
                            this._readyPromise = Promise.resolve();
                            if (typeof sink.start === 'function') {
                                this._readyPromise = Promise.resolve(sink.start(this._controller));
                            }
                        };
                        Object.defineProperty(global.WritableStream.prototype, 'locked', { get: function() { return !!this._locked; } });
                        global.WritableStream.prototype.getWriter = function() {
                            if (this._locked) throw new TypeError('WritableStream is locked');
                            var selfSink = this;
                            this._locked = true;
                            return {
                                ready: Promise.resolve(),
                                closed: Promise.resolve(),
                                write: function(chunk) {
                                    if (selfSink._closed) return Promise.reject(new TypeError('WritableStream is closed'));
                                    return selfSink._readyPromise.then(function() { return selfSink._write(chunk, selfSink._controller); });
                                },
                                close: function() {
                                    selfSink._closed = true;
                                    return selfSink._readyPromise.then(function() { return selfSink._close(); });
                                },
                                abort: function(reason) {
                                    selfSink._closed = true;
                                    return Promise.resolve(selfSink._abort(reason));
                                },
                                releaseLock: function() { selfSink._locked = false; }
                            };
                        };
                        global.WritableStream.prototype.close = function() { var w = this.getWriter(); return w.close().then(function(){ w.releaseLock(); }); };
                        global.WritableStream.prototype.abort = function(r) { var w = this.getWriter(); return w.abort(r).then(function(){ w.releaseLock(); }); };
                    }

                    if (typeof global.TransformStream === 'undefined') {
                        global.TransformStream = function TransformStream(transformer) {
                            var tr = transformer || {};
                            var readCtrl = null;
                            var readable = new global.ReadableStream({
                                start: function(c) { readCtrl = c; }
                            });
                            var wrapCtrl = {
                                enqueue: function(chunk) { readCtrl.enqueue(chunk); },
                                terminate: function() { readCtrl.close(); },
                                error: function(e) { readCtrl.error(e); }
                            };
                            var startPromise = typeof tr.start === 'function' ? Promise.resolve(tr.start(wrapCtrl)) : Promise.resolve();
                            var writable = new global.WritableStream({
                                write: function(chunk) {
                                    return startPromise.then(function() {
                                        if (typeof tr.transform === 'function') return tr.transform(chunk, wrapCtrl);
                                        wrapCtrl.enqueue(chunk);
                                    });
                                },
                                close: function() {
                                    return startPromise.then(function() {
                                        if (typeof tr.flush === 'function') return tr.flush(wrapCtrl);
                                    }).then(function() { wrapCtrl.terminate(); });
                                },
                                abort: function(r) { wrapCtrl.error(r); }
                            });
                            this.readable = readable;
                            this.writable = writable;
                        };
                    }

                    if (typeof global.TextEncoderStream === 'undefined') {
                        global.TextEncoderStream = function TextEncoderStream() {
                            var enc = new global.TextEncoder();
                            return new global.TransformStream({
                                transform: function(chunk, controller) {
                                    controller.enqueue(enc.encode(String(chunk)));
                                }
                            });
                        };
                    }
                    if (typeof global.TextDecoderStream === 'undefined') {
                        global.TextDecoderStream = function TextDecoderStream(label, options) {
                            var dec = new global.TextDecoder(label, options);
                            return new global.TransformStream({
                                transform: function(chunk, controller) {
                                    var text = dec.decode(chunk, { stream: true });
                                    if (text) controller.enqueue(text);
                                },
                                flush: function(controller) {
                                    var tail = dec.decode();
                                    if (tail) controller.enqueue(tail);
                                }
                            });
                        };
                    }

                    // Pure-JS RFC 1951 / 1950 / 1952 DEFLATE / ZLIB / GZIP CompressionStream & DecompressionStream
                    function __buildHuffmanTable(lengths, numSyms) {
                        var maxBits = 15;
                        var count = new Int32Array(maxBits + 1);
                        for (var i = 0; i < numSyms; i++) count[lengths[i]]++;
                        var offsets = new Int32Array(maxBits + 1);
                        var left = 1;
                        var firstCode = new Int32Array(maxBits + 1);
                        var firstSym = new Int32Array(maxBits + 1);
                        var total = 0;
                        for (var len = 1; len <= maxBits; len++) {
                            left <<= 1;
                            left -= count[len];
                            if (left < 0) throw new Error('Invalid Huffman tree');
                            firstSym[len] = total;
                            firstCode[len] = (len === 1 ? 0 : (firstCode[len - 1] + count[len - 1]) << 1);
                            offsets[len] = total;
                            total += count[len];
                        }
                        var syms = new Uint16Array(Math.max(total, 1));
                        for (var s = 0; s < numSyms; s++) {
                            var l = lengths[s];
                            if (l !== 0) syms[offsets[l]++] = s;
                        }
                        return { count: count, firstCode: firstCode, firstSym: firstSym, syms: syms, maxBits: maxBits };
                    }
                    var __fixedLitTable = null, __fixedDistTable = null;
                    function __getFixedTables() {
                        if (__fixedLitTable) return;
                        var ll = new Uint8Array(288);
                        var i;
                        for (i = 0; i <= 143; i++) ll[i] = 8;
                        for (i = 144; i <= 255; i++) ll[i] = 9;
                        for (i = 256; i <= 279; i++) ll[i] = 7;
                        for (i = 280; i <= 287; i++) ll[i] = 8;
                        __fixedLitTable = __buildHuffmanTable(ll, 288);
                        var dl = new Uint8Array(32);
                        for (i = 0; i < 32; i++) dl[i] = 5;
                        __fixedDistTable = __buildHuffmanTable(dl, 32);
                    }
                    var __LEN_BASE = [3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258];
                    var __LEN_EXTRA = [0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0];
                    var __DIST_BASE = [1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577];
                    var __DIST_EXTRA = [0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13];
                    var __CL_ORDER = [16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15];
                    function __inflateDeflateRaw(src, startOffset) {
                        var bytePos = startOffset || 0;
                        var bitBuf = 0;
                        var bitCnt = 0;
                        function needBits(n) {
                            while (bitCnt < n) {
                                if (bytePos >= src.length) throw new Error('Unexpected end of compressed data');
                                bitBuf |= (src[bytePos++] << bitCnt);
                                bitCnt += 8;
                            }
                        }
                        function readBits(n) {
                            if (n === 0) return 0;
                            needBits(n);
                            var val = bitBuf & ((1 << n) - 1);
                            bitBuf >>>= n;
                            bitCnt -= n;
                            return val;
                        }
                        function alignByte() {
                            bitBuf = 0;
                            bitCnt = 0;
                        }
                        function decodeSym(tbl) {
                            var code = 0;
                            for (var len = 1; len <= tbl.maxBits; len++) {
                                code = (code << 1) | readBits(1);
                                var cnt = tbl.count[len];
                                if (cnt > 0 && code >= tbl.firstCode[len] && code - tbl.firstCode[len] < cnt) {
                                    return tbl.syms[tbl.firstSym[len] + (code - tbl.firstCode[len])];
                                }
                            }
                            throw new Error('Invalid Huffman symbol in compressed stream');
                        }
                        var out = [];
                        var bfinal = 0;
                        do {
                            bfinal = readBits(1);
                            var btype = readBits(2);
                            if (btype === 0) {
                                alignByte();
                                if (bytePos + 4 > src.length) throw new Error('Truncated stored block');
                                var len = src[bytePos] | (src[bytePos + 1] << 8);
                                var nlen = src[bytePos + 2] | (src[bytePos + 3] << 8);
                                bytePos += 4;
                                if (((len ^ 0xFFFF) & 0xFFFF) !== nlen) throw new Error('Corrupt stored block length');
                                if (bytePos + len > src.length) throw new Error('Truncated stored block data');
                                for (var i = 0; i < len; i++) out.push(src[bytePos++]);
                            } else if (btype === 1 || btype === 2) {
                                var litTbl, distTbl;
                                if (btype === 1) {
                                    __getFixedTables();
                                    litTbl = __fixedLitTable;
                                    distTbl = __fixedDistTable;
                                } else {
                                    var hlit = readBits(5) + 257;
                                    var hdist = readBits(5) + 1;
                                    var hclen = readBits(4) + 4;
                                    var clLengths = new Uint8Array(19);
                                    for (var c = 0; c < hclen; c++) clLengths[__CL_ORDER[c]] = readBits(3);
                                    var clTbl = __buildHuffmanTable(clLengths, 19);
                                    var allLengths = new Uint8Array(hlit + hdist);
                                    var idx = 0;
                                    while (idx < hlit + hdist) {
                                        var sym = decodeSym(clTbl);
                                        if (sym < 16) {
                                            allLengths[idx++] = sym;
                                        } else {
                                            var rep = 0, val = 0;
                                            if (sym === 16) {
                                                if (idx === 0) throw new Error('Invalid repeat code 16');
                                                val = allLengths[idx - 1];
                                                rep = 3 + readBits(2);
                                            } else if (sym === 17) {
                                                val = 0;
                                                rep = 3 + readBits(3);
                                            } else {
                                                val = 0;
                                                rep = 11 + readBits(7);
                                            }
                                            while (rep-- > 0 && idx < allLengths.length) allLengths[idx++] = val;
                                        }
                                    }
                                    litTbl = __buildHuffmanTable(allLengths.subarray(0, hlit), hlit);
                                    distTbl = __buildHuffmanTable(allLengths.subarray(hlit), hdist);
                                }
                                while (true) {
                                    var sym = decodeSym(litTbl);
                                    if (sym < 256) {
                                        out.push(sym);
                                    } else if (sym === 256) {
                                        break;
                                    } else {
                                        var lidx = sym - 257;
                                        if (lidx < 0 || lidx >= __LEN_BASE.length) throw new Error('Invalid length symbol: ' + sym);
                                        var copyLen = __LEN_BASE[lidx] + readBits(__LEN_EXTRA[lidx]);
                                        var dSym = decodeSym(distTbl);
                                        if (dSym >= __DIST_BASE.length) throw new Error('Invalid distance symbol: ' + dSym);
                                        var dist = __DIST_BASE[dSym] + readBits(__DIST_EXTRA[dSym]);
                                        if (dist > out.length) throw new Error('Invalid lookback distance in compressed stream');
                                        for (var k = 0; k < copyLen; k++) {
                                            out.push(out[out.length - dist]);
                                        }
                                    }
                                }
                            } else {
                                throw new Error('Reserved DEFLATE block type 3');
                            }
                        } while (!bfinal);
                        return new Uint8Array(out);
                    }
                    function __decompressBytes(format, input) {
                        var fmt = String(format || '').toLowerCase();
                        var off = 0;
                        if (fmt === 'gzip') {
                            if (input.length < 18 || input[0] !== 0x1F || input[1] !== 0x8B || input[2] !== 0x08) {
                                throw new TypeError('Invalid GZIP header');
                            }
                            var flg = input[3];
                            off = 10;
                            if (flg & 4) {
                                var xlen = input[off] | (input[off + 1] << 8);
                                off += 2 + xlen;
                            }
                            if (flg & 8) { while (off < input.length && input[off++] !== 0) {} }
                            if (flg & 16) { while (off < input.length && input[off++] !== 0) {} }
                            if (flg & 2) { off += 2; }
                        } else if (fmt === 'deflate') {
                            if (input.length < 6) throw new TypeError('Invalid zlib header');
                            var flgByte = input[1];
                            off = 2 + ((flgByte & 0x20) ? 4 : 0);
                        } else if (fmt !== 'deflate-raw') {
                            throw new TypeError('Unsupported compression format: ' + format);
                        }
                        return __inflateDeflateRaw(input, off);
                    }
                    var __crcTable = null;
                    function __crc32(bytes) {
                        if (!__crcTable) {
                            __crcTable = new Uint32Array(256);
                            for (var n = 0; n < 256; n++) {
                                var c = n;
                                for (var k = 0; k < 8; k++) c = (c & 1) ? (0xEDB88320 ^ (c >>> 1)) : (c >>> 1);
                                __crcTable[n] = c >>> 0;
                            }
                        }
                        var crc = 0xFFFFFFFF;
                        for (var i = 0; i < bytes.length; i++) crc = __crcTable[(crc ^ bytes[i]) & 0xFF] ^ (crc >>> 8);
                        return (crc ^ 0xFFFFFFFF) >>> 0;
                    }
                    function __adler32(bytes) {
                        var s1 = 1, s2 = 0;
                        for (var i = 0; i < bytes.length; i++) {
                            s1 = (s1 + bytes[i]) % 65521;
                            s2 = (s2 + s1) % 65521;
                        }
                        return ((s2 << 16) | s1) >>> 0;
                    }
                    function __compressBytes(format, input) {
                        var fmt = String(format || '').toLowerCase();
                        if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                            throw new TypeError('Unsupported compression format: ' + format);
                        }
                        var blocks = [];
                        var pos = 0;
                        do {
                            var remaining = input.length - pos;
                            var chunkLen = Math.min(remaining, 65535);
                            var isLast = (pos + chunkLen) >= input.length ? 1 : 0;
                            var header = new Uint8Array(5 + chunkLen);
                            header[0] = isLast;
                            header[1] = chunkLen & 0xFF;
                            header[2] = (chunkLen >>> 8) & 0xFF;
                            var nlen = (~chunkLen) & 0xFFFF;
                            header[3] = nlen & 0xFF;
                            header[4] = (nlen >>> 8) & 0xFF;
                            if (chunkLen > 0) header.set(input.subarray(pos, pos + chunkLen), 5);
                            blocks.push(header);
                            pos += chunkLen;
                        } while (pos < input.length);
                        var rawLen = 0;
                        for (var i = 0; i < blocks.length; i++) rawLen += blocks[i].length;
                        var prefix = fmt === 'gzip' ? 10 : (fmt === 'deflate' ? 2 : 0);
                        var suffix = fmt === 'gzip' ? 8 : (fmt === 'deflate' ? 4 : 0);
                        var out = new Uint8Array(prefix + rawLen + suffix);
                        if (fmt === 'gzip') {
                            out[0] = 0x1F; out[1] = 0x8B; out[2] = 0x08; out[9] = 0xFF;
                        } else if (fmt === 'deflate') {
                            out[0] = 0x78; out[1] = 0x9C;
                        }
                        var wp = prefix;
                        for (var j = 0; j < blocks.length; j++) { out.set(blocks[j], wp); wp += blocks[j].length; }
                        var view = new DataView(out.buffer);
                        if (fmt === 'gzip') {
                            view.setUint32(wp, __crc32(input), true);
                            view.setUint32(wp + 4, input.length >>> 0, true);
                        } else if (fmt === 'deflate') {
                            view.setUint32(wp, __adler32(input), false);
                        }
                        return out;
                    }
                    if (typeof global.DecompressionStream === 'undefined') {
                        global.DecompressionStream = function DecompressionStream(format) {
                            var fmt = String(format || '').toLowerCase();
                            if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                                throw new TypeError('Unsupported compression format: ' + format);
                            }
                            var chunks = [];
                            return new global.TransformStream({
                                transform: function(chunk) { chunks.push(__toUint8(chunk)); },
                                flush: function(controller) {
                                    var total = 0;
                                    for (var i = 0; i < chunks.length; i++) total += chunks[i].length;
                                    var all = new Uint8Array(total);
                                    var off = 0;
                                    for (var i = 0; i < chunks.length; i++) { all.set(chunks[i], off); off += chunks[i].length; }
                                    controller.enqueue(__decompressBytes(fmt, all));
                                }
                            });
                        };
                    }
                    if (typeof global.CompressionStream === 'undefined') {
                        global.CompressionStream = function CompressionStream(format) {
                            var fmt = String(format || '').toLowerCase();
                            if (fmt !== 'gzip' && fmt !== 'deflate' && fmt !== 'deflate-raw') {
                                throw new TypeError('Unsupported compression format: ' + format);
                            }
                            var chunks = [];
                            return new global.TransformStream({
                                transform: function(chunk) { chunks.push(__toUint8(chunk)); },
                                flush: function(controller) {
                                    var total = 0;
                                    for (var i = 0; i < chunks.length; i++) total += chunks[i].length;
                                    var all = new Uint8Array(total);
                                    var off = 0;
                                    for (var i = 0; i < chunks.length; i++) { all.set(chunks[i], off); off += chunks[i].length; }
                                    controller.enqueue(__compressBytes(fmt, all));
                                }
                            });
                        };
                    }

                    var __objectUrls = {};
                    if (global.URL && typeof global.URL.createObjectURL !== 'function') {
                        global.URL.createObjectURL = function(blob) {
                            var url = 'blob:chrome-extension://' + extId + '/' + global.crypto.randomUUID();
                            __objectUrls[url] = blob;
                            return url;
                        };
                        global.URL.revokeObjectURL = function(url) {
                            delete __objectUrls[String(url || '')];
                        };
                    }

                    function __concatUint8(arrays) {
                        var total = 0;
                        for (var i = 0; i < arrays.length; i++) total += arrays[i].length;
                        var out = new Uint8Array(total);
                        var off = 0;
                        for (var i = 0; i < arrays.length; i++) { out.set(arrays[i], off); off += arrays[i].length; }
                        return out;
                    }

                    if (typeof global.Blob === 'undefined') {
                        global.Blob = function Blob(parts, options) {
                            this.type = (options && options.type) ? String(options.type).toLowerCase() : '';
                            var byteParts = [];
                            var enc = new global.TextEncoder();
                            if (parts && typeof parts[Symbol.iterator] === 'function') {
                                var list = Array.isArray(parts) ? parts : Array.from(parts);
                                for (var i = 0; i < list.length; i++) {
                                    var part = list[i];
                                    if (part instanceof global.Blob) byteParts.push(part._bytes ? part._bytes : enc.encode(part._text || ''));
                                    else if (part instanceof Uint8Array) byteParts.push(new Uint8Array(part));
                                    else if (part instanceof ArrayBuffer) byteParts.push(new Uint8Array(part));
                                    else if (ArrayBuffer.isView(part)) byteParts.push(new Uint8Array(part.buffer.slice(part.byteOffset, part.byteOffset + part.byteLength)));
                                    else if (part !== null && part !== undefined) byteParts.push(enc.encode(String(part)));
                                }
                            }
                            this._bytes = __concatUint8(byteParts);
                            this.size = this._bytes.length;
                        };
                        global.Blob.prototype.bytes = function() {
                            return Promise.resolve(new Uint8Array(this._bytes));
                        };
                        global.Blob.prototype.arrayBuffer = function() {
                            return Promise.resolve(this._bytes.slice().buffer);
                        };
                        global.Blob.prototype.text = function() {
                            return Promise.resolve(new global.TextDecoder().decode(this._bytes));
                        };
                        global.Blob.prototype.stream = function() {
                            var data = new Uint8Array(this._bytes);
                            return new global.ReadableStream({
                                start: function(controller) {
                                    if (data.length > 0) controller.enqueue(data);
                                    controller.close();
                                }
                            });
                        };
                        global.Blob.prototype.slice = function(start, end, type) {
                            var s = start === undefined ? 0 : (start < 0 ? Math.max(this.size + start, 0) : Math.min(start, this.size));
                            var e = end === undefined ? this.size : (end < 0 ? Math.max(this.size + end, 0) : Math.min(end, this.size));
                            var sliced = e > s ? this._bytes.subarray(s, e) : new Uint8Array(0);
                            return new global.Blob([sliced], { type: type || '' });
                        };
                    }
                    if (typeof global.File === 'undefined') {
                        global.File = function File(bits, name, options) {
                            global.Blob.call(this, bits, options);
                            this.name = String(name || '');
                            this.lastModified = (options && options.lastModified !== undefined) ? Number(options.lastModified) : Date.now();
                        };
                        global.File.prototype = Object.create(global.Blob.prototype);
                        global.File.prototype.constructor = global.File;
                    }
                    if (typeof global.FormData === 'undefined') {
                        global.FormData = function FormData() { this._entries = []; };
                        global.FormData.prototype.append = function(name, value, filename) {
                            var v = (value instanceof global.Blob && !(value instanceof global.File) && filename)
                                ? new global.File([value], filename, { type: value.type }) : value;
                            this._entries.push([String(name), v instanceof global.Blob ? v : String(v)]);
                        };
                        global.FormData.prototype.set = function(name, value, filename) {
                            var k = String(name);
                            this._entries = this._entries.filter(function(e) { return e[0] !== k; });
                            this.append(k, value, filename);
                        };
                        global.FormData.prototype.delete = function(name) {
                            var k = String(name);
                            this._entries = this._entries.filter(function(e) { return e[0] !== k; });
                        };
                        global.FormData.prototype.get = function(name) {
                            var k = String(name);
                            for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === k) return this._entries[i][1];
                            return null;
                        };
                        global.FormData.prototype.getAll = function(name) {
                            var k = String(name);
                            return this._entries.filter(function(e) { return e[0] === k; }).map(function(e) { return e[1]; });
                        };
                        global.FormData.prototype.has = function(name) { return this.get(name) !== null; };
                        global.FormData.prototype.entries = function() { return this._entries.slice()[Symbol.iterator](); };
                        global.FormData.prototype.keys = function() { return this._entries.map(function(e) { return e[0]; })[Symbol.iterator](); };
                        global.FormData.prototype.values = function() { return this._entries.map(function(e) { return e[1]; })[Symbol.iterator](); };
                        global.FormData.prototype.forEach = function(fn, thisArg) { this._entries.forEach(function(e) { fn.call(thisArg, e[1], e[0], this); }, this); };
                        if (typeof Symbol !== 'undefined' && Symbol.iterator) {
                            global.FormData.prototype[Symbol.iterator] = global.FormData.prototype.entries;
                        }
                    }

                    function __drainStreamToBytes(stream) {
                        var reader = stream.getReader();
                        var parts = [];
                        function step() {
                            return reader.read().then(function(res) {
                                if (res.done) {
                                    reader.releaseLock();
                                    return __concatUint8(parts);
                                }
                                parts.push(__toUint8(res.value));
                                return step();
                            });
                        }
                        return step();
                    }

                    if (typeof global.Request === 'undefined') {
                        global.Request = function Request(input, init) {
                            init = init || {};
                            var isReq = input && typeof input === 'object' && typeof input.url === 'string';
                            this.url = isReq ? input.url : String(input || '');
                            this.method = String(init.method || (isReq ? input.method : 'GET') || 'GET').toUpperCase();
                            this.headers = new global.Headers(init.headers || (isReq ? input.headers : undefined));
                            this.body = init.body !== undefined ? init.body : (isReq ? input.body : null);
                            this.bodyUsed = false;
                            this.credentials = init.credentials || (isReq ? input.credentials : 'include') || 'include';
                            this.mode = init.mode || (isReq ? input.mode : 'cors') || 'cors';
                            this.cache = init.cache || (isReq ? input.cache : 'default') || 'default';
                            this.redirect = init.redirect || (isReq ? input.redirect : 'follow') || 'follow';
                            this.signal = init.signal || (isReq ? input.signal : undefined);
                        };
                        global.Request.prototype._readBytes = function() {
                            this.bodyUsed = true;
                            if (this.body === null || this.body === undefined) return Promise.resolve(new Uint8Array(0));
                            if (this.body instanceof global.Blob) return this.body.bytes();
                            if (this.body instanceof global.ReadableStream) return __drainStreamToBytes(this.body);
                            if (this.body instanceof ArrayBuffer || ArrayBuffer.isView(this.body)) return Promise.resolve(__toUint8(this.body).slice());
                            return Promise.resolve(new global.TextEncoder().encode(String(this.body)));
                        };
                        global.Request.prototype.bytes = function() { return this._readBytes(); };
                        global.Request.prototype.arrayBuffer = function() { return this._readBytes().then(function(b) { return b.buffer; }); };
                        global.Request.prototype.text = function() { return this._readBytes().then(function(b) { return new global.TextDecoder().decode(b); }); };
                        global.Request.prototype.json = function() { return this.text().then(function(t) { return JSON.parse(t); }); };
                        global.Request.prototype.blob = function() {
                            var ct = this.headers.get('content-type') || '';
                            return this._readBytes().then(function(b) { return new global.Blob([b], { type: ct }); });
                        };
                        global.Request.prototype.clone = function() {
                            return new global.Request(this.url, {
                                method: this.method,
                                headers: this.headers,
                                body: this.body,
                                credentials: this.credentials,
                                mode: this.mode,
                                cache: this.cache,
                                redirect: this.redirect,
                                signal: this.signal
                            });
                        };
                    }

                    if (typeof global.Response === 'undefined') {
                        global.Response = function Response(body, init) {
                            init = init || {};
                            this.status = init.status !== undefined ? Number(init.status) : 200;
                            this.ok = this.status >= 200 && this.status < 300;
                            this.statusText = init.statusText !== undefined ? String(init.statusText) : (this.ok ? 'OK' : '');
                            this.url = String(init.url || '');
                            this.type = init.type || 'basic';
                            this.redirected = !!init.redirected;
                            this.bodyUsed = false;
                            this.headers = new global.Headers(init.headers || {});
                            this._bodyStream = null;
                            this._bodyBytes = null;
                            this._bodyText = '';
                            this._bodyBase64 = (init._bodyBase64 !== undefined && init._bodyBase64 !== null && init._bodyBase64 !== '') ? String(init._bodyBase64) : null;

                            if (body instanceof global.ReadableStream) {
                                this._bodyStream = body;
                            } else if (body instanceof global.Blob) {
                                this._bodyBytes = new Uint8Array(body._bytes);
                                if (!this.headers.has('content-type') && body.type) this.headers.set('content-type', body.type);
                            } else if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) {
                                this._bodyBytes = new Uint8Array(__toUint8(body));
                            } else if (body instanceof global.URLSearchParams) {
                                this._bodyText = body.toString();
                                if (!this.headers.has('content-type')) this.headers.set('content-type', 'application/x-www-form-urlencoded;charset=UTF-8');
                            } else if (body !== undefined && body !== null) {
                                this._bodyText = String(body);
                            }
                        };
                        global.Response.prototype._resolveBytes = function() {
                            if (this.bodyUsed) return Promise.reject(new TypeError('Response body has already been consumed'));
                            this.bodyUsed = true;
                            if (this._bodyStream) return __drainStreamToBytes(this._bodyStream);
                            if (this._bodyBytes !== null) return Promise.resolve(new Uint8Array(this._bodyBytes));
                            if (this._bodyBase64 !== null) {
                                this._bodyBytes = __base64ToUint8(this._bodyBase64);
                                return Promise.resolve(new Uint8Array(this._bodyBytes));
                            }
                            this._bodyBytes = new global.TextEncoder().encode(this._bodyText || '');
                            return Promise.resolve(new Uint8Array(this._bodyBytes));
                        };
                        Object.defineProperty(global.Response.prototype, 'body', {
                            get: function() {
                                if (this._bodyStream) return this._bodyStream;
                                if (this.status === 204 || this.status === 205 || this.status === 304) return null;
                                var selfResp = this;
                                this._bodyStream = new global.ReadableStream({
                                    start: function(controller) {
                                        var bytes = selfResp._bodyBytes !== null
                                            ? selfResp._bodyBytes
                                            : (selfResp._bodyBase64 !== null
                                                ? __base64ToUint8(selfResp._bodyBase64)
                                                : new global.TextEncoder().encode(selfResp._bodyText || ''));
                                        if (bytes && bytes.length > 0) controller.enqueue(bytes);
                                        controller.close();
                                    }
                                });
                                return this._bodyStream;
                            }
                        });
                        global.Response.prototype.bytes = function() { return this._resolveBytes(); };
                        global.Response.prototype.arrayBuffer = function() {
                            return this._resolveBytes().then(function(b) { return b.buffer; });
                        };
                        global.Response.prototype.text = function() {
                            if (!this._bodyStream && this._bodyBase64 === null && this._bodyBytes === null) {
                                if (this.bodyUsed) return Promise.reject(new TypeError('Response body has already been consumed'));
                                this.bodyUsed = true;
                                return Promise.resolve(this._bodyText || '');
                            }
                            return this._resolveBytes().then(function(b) { return new global.TextDecoder().decode(b); });
                        };
                        global.Response.prototype.json = function() {
                            return this.text().then(function(t) { return JSON.parse(t || 'null'); });
                        };
                        global.Response.prototype.blob = function() {
                            var ct = this.headers.get('content-type') || '';
                            return this._resolveBytes().then(function(b) { return new global.Blob([b], { type: ct }); });
                        };
                        global.Response.prototype.clone = function() {
                            if (this._bodyStream) {
                                var teed = this._bodyStream.tee();
                                this._bodyStream = teed[0];
                                return new global.Response(teed[1], {
                                    status: this.status,
                                    statusText: this.statusText,
                                    url: this.url,
                                    type: this.type,
                                    redirected: this.redirected,
                                    headers: this.headers
                                });
                            }
                            var bodyArg = this._bodyBytes !== null ? new Uint8Array(this._bodyBytes) : this._bodyText;
                            return new global.Response(bodyArg, {
                                status: this.status,
                                statusText: this.statusText,
                                url: this.url,
                                type: this.type,
                                redirected: this.redirected,
                                headers: this.headers,
                                _bodyBase64: this._bodyBase64
                            });
                        };
                        global.Response.json = function(data, init) {
                            var opts = Object.assign({}, init || {});
                            var headers = new global.Headers(opts.headers || {});
                            if (!headers.has('content-type')) headers.set('content-type', 'application/json');
                            opts.headers = headers;
                            return new global.Response(JSON.stringify(data), opts);
                        };
                        global.Response.error = function() {
                            return new global.Response(null, { status: 0, statusText: '', type: 'error' });
                        };
                        global.Response.redirect = function(url, status) {
                            return new global.Response(null, { status: status || 302, headers: { location: String(url || '') } });
                        };
                    }

                    function __resolveFetchUrl(raw) {
                        var str = String(raw || '').trim();
                        if (!str) return str;
                        if (/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(str)) return str;
                        try {
                            return new global.URL(str, global.location.href).href;
                        } catch (_) {
                            return 'chrome-extension://' + extId + '/' + str.replace(/^\/+/, '');
                        }
                    }

                    global.fetch = function(input, init) {
                        var isReq = input && typeof input === 'object' && typeof input.url === 'string';
                        var rawUrl = (typeof input === 'string') ? input : (isReq ? input.url : String(input));
                        var url = __resolveFetchUrl(rawUrl);
                        init = init || {};
                        var signal = init.signal || (isReq ? input.signal : undefined);
                        if (signal && signal.aborted) {
                            return Promise.reject(signal.reason || new global.DOMException('The operation was aborted.', 'AbortError'));
                        }
                        if (url.indexOf('blob:') === 0 && __objectUrls[url]) {
                            var blob = __objectUrls[url];
                            return Promise.resolve(new global.Response(blob, {
                                status: 200,
                                statusText: 'OK',
                                url: url,
                                headers: { 'content-type': blob.type || 'application/octet-stream', 'content-length': String(blob.size) }
                            }));
                        }
                        var headers = {};
                        var h = init.headers || (isReq ? input.headers : null) || {};
                        if (typeof h.forEach === 'function') h.forEach(function(v, k) { headers[k] = v; });
                        else for (var hk in h) if (Object.prototype.hasOwnProperty.call(h, hk)) headers[hk] = h[hk];
                        var rawBody = init.body !== undefined ? init.body : (isReq ? input.body : null);
                        var body = null;
                        var bodyBase64 = null;
                        if (rawBody !== undefined && rawBody !== null) {
                            if (rawBody instanceof ArrayBuffer || ArrayBuffer.isView(rawBody)) {
                                bodyBase64 = __uint8ToBase64(__toUint8(rawBody));
                            } else if (rawBody instanceof global.Blob) {
                                bodyBase64 = __uint8ToBase64(rawBody._bytes);
                            } else if (rawBody instanceof global.URLSearchParams) {
                                body = rawBody.toString();
                            } else {
                                body = String(rawBody);
                            }
                        }
                        var method = String(init.method || (isReq ? input.method : 'GET') || 'GET').toUpperCase();
                        var credentials = init.credentials || (isReq ? input.credentials : 'include') || 'include';
                        var redirect = String(init.redirect || (isReq ? input.redirect : 'follow') || 'follow').toLowerCase();
                        return new Promise(function(resolve, reject) {
                            var settled = false;
                            var fetchReqId = null;
                            if (signal) {
                                signal.addEventListener('abort', function() {
                                    if (!settled) {
                                        settled = true;
                                        if (fetchReqId) {
                                            __callHost('runtime.fetchAbort', [fetchReqId]).catch(function() {});
                                        }
                                        reject(signal.reason || new global.DOMException('The operation was aborted.', 'AbortError'));
                                    }
                                }, { once: true });
                            }
                            __callHost('runtime.fetch', [{
                                url: url,
                                method: method,
                                headers: headers,
                                body: body,
                                bodyBase64: bodyBase64,
                                credentials: credentials,
                                redirect: redirect
                            }], null, function(id) { fetchReqId = id; }).then(function(raw) {
                                if (settled) return;
                                settled = true;
                                raw = raw || {};
                                var b64 = (raw.bodyBase64 && String(raw.bodyBase64).length > 0) ? String(raw.bodyBase64) : null;
                                var initialBody = b64 !== null ? null : (raw.body || '');
                                resolve(new global.Response(initialBody, {
                                    status: Number(raw.status || 0),
                                    statusText: String(raw.statusText || ''),
                                    url: String(raw.url || url),
                                    redirected: !!raw.redirected,
                                    headers: raw.headers || {},
                                    _bodyBase64: b64
                                }));
                            }, function(err) {
                                if (!settled) { settled = true; reject(err); }
                            });
                        });
                    };

                    if (typeof global.WebAssembly === 'object' && global.WebAssembly !== null) {
                        if (typeof global.WebAssembly.compileStreaming !== 'function') {
                            global.WebAssembly.compileStreaming = function(sourcePromise) {
                                return Promise.resolve(sourcePromise)
                                    .then(function(resp) { return resp.arrayBuffer(); })
                                    .then(function(buf) { return global.WebAssembly.compile(buf); });
                            };
                        }
                        if (typeof global.WebAssembly.instantiateStreaming !== 'function') {
                            global.WebAssembly.instantiateStreaming = function(sourcePromise, importObject) {
                                return Promise.resolve(sourcePromise)
                                    .then(function(resp) { return resp.arrayBuffer(); })
                                    .then(function(buf) { return global.WebAssembly.instantiate(buf, importObject); });
                            };
                        }
                    }

                    // Host-backed WebSocket implementation (OkHttp WebSocket bridge for VPN & live extensions)
                    var __wsRegistry = {};
                    var __wsCounter = 1;
                    if (typeof global.WebSocket === 'undefined') {
                        global.WebSocket = function WebSocket(url, protocols) {
                            global.EventTarget.call(this);
                            var targetUrl = String(url || '').trim();
                            if (!/^wss?:\/\//i.test(targetUrl)) {
                                throw new global.DOMException("The URL '" + targetUrl + "' is invalid.", 'SyntaxError');
                            }
                            this.url = targetUrl;
                            this.readyState = 0; // CONNECTING
                            this.bufferedAmount = 0;
                            this.extensions = '';
                            this.protocol = '';
                            this.binaryType = 'blob';
                            this.onopen = null;
                            this.onmessage = null;
                            this.onerror = null;
                            this.onclose = null;
                            this._wsId = 'ws_' + (__wsCounter++) + '_' + Date.now();
                            __wsRegistry[this._wsId] = this;
                            var protoList = [];
                            if (typeof protocols === 'string' && protocols) protoList = [protocols];
                            else if (Array.isArray(protocols)) protoList = protocols.map(String);
                            __callHost('runtime.wsConnect', [{ id: this._wsId, url: targetUrl, protocols: protoList }]);
                        };
                        global.WebSocket.CONNECTING = 0;
                        global.WebSocket.OPEN = 1;
                        global.WebSocket.CLOSING = 2;
                        global.WebSocket.CLOSED = 3;
                        global.WebSocket.prototype = Object.create(global.EventTarget.prototype);
                        global.WebSocket.prototype.constructor = global.WebSocket;
                        global.WebSocket.prototype.CONNECTING = 0;
                        global.WebSocket.prototype.OPEN = 1;
                        global.WebSocket.prototype.CLOSING = 2;
                        global.WebSocket.prototype.CLOSED = 3;
                        global.WebSocket.prototype.send = function(data) {
                            if (this.readyState === 0) {
                                throw new global.DOMException('Still in CONNECTING state.', 'InvalidStateError');
                            }
                            if (this.readyState !== 1) return;
                            if (typeof data === 'string') {
                                __callHost('runtime.wsSend', [{ id: this._wsId, isBinary: false, data: data }]);
                            } else if (data instanceof ArrayBuffer || ArrayBuffer.isView(data)) {
                                var bytes = __toUint8(data);
                                __callHost('runtime.wsSend', [{ id: this._wsId, isBinary: true, dataBase64: __uint8ToBase64(bytes) }]);
                            } else if (data && typeof data.bytes === 'function') {
                                var selfWs = this;
                                data.bytes().then(function(b) {
                                    __callHost('runtime.wsSend', [{ id: selfWs._wsId, isBinary: true, dataBase64: __uint8ToBase64(b) }]);
                                });
                            } else {
                                __callHost('runtime.wsSend', [{ id: this._wsId, isBinary: false, data: String(data) }]);
                            }
                        };
                        global.WebSocket.prototype.close = function(code, reason) {
                            if (this.readyState === 2 || this.readyState === 3) return;
                            this.readyState = 2;
                            __callHost('runtime.wsClose', [{ id: this._wsId, code: code || 1000, reason: reason ? String(reason) : '' }]);
                        };
                    }

                    // Worker concurrency & messaging primitives (BroadcastChannel, MessageChannel, navigator.locks)
                    if (typeof global.MessageChannel === 'undefined') {
                        global.MessagePort = function MessagePort() {
                            global.EventTarget.call(this);
                            this.onmessage = null;
                            this.onmessageerror = null;
                            this._peer = null;
                            this._started = false;
                        };
                        global.MessagePort.prototype = Object.create(global.EventTarget.prototype);
                        global.MessagePort.prototype.constructor = global.MessagePort;
                        global.MessagePort.prototype.start = function() { this._started = true; };
                        global.MessagePort.prototype.close = function() { this._peer = null; };
                        global.MessagePort.prototype.postMessage = function(data) {
                            var peer = this._peer;
                            if (!peer) return;
                            Promise.resolve().then(function() {
                                var evt = { type: 'message', data: data, target: peer, currentTarget: peer };
                                if (typeof peer.onmessage === 'function') peer.onmessage(evt);
                                peer.dispatchEvent(evt);
                            });
                        };
                        global.MessageChannel = function MessageChannel() {
                            this.port1 = new global.MessagePort();
                            this.port2 = new global.MessagePort();
                            this.port1._peer = this.port2;
                            this.port2._peer = this.port1;
                        };
                    }

                    if (typeof global.BroadcastChannel === 'undefined') {
                        var __bcRegistry = {};
                        global.BroadcastChannel = function BroadcastChannel(name) {
                            global.EventTarget.call(this);
                            this.name = String(name || '');
                            this.onmessage = null;
                            this.onmessageerror = null;
                            this._closed = false;
                            var list = __bcRegistry[this.name] || (__bcRegistry[this.name] = []);
                            list.push(this);
                        };
                        global.BroadcastChannel.prototype = Object.create(global.EventTarget.prototype);
                        global.BroadcastChannel.prototype.constructor = global.BroadcastChannel;
                        global.BroadcastChannel.prototype.postMessage = function(data) {
                            if (this._closed) throw new global.DOMException('Channel is closed', 'InvalidStateError');
                            var selfBc = this;
                            var list = (__bcRegistry[this.name] || []).slice();
                            Promise.resolve().then(function() {
                                list.forEach(function(peer) {
                                    if (peer === selfBc || peer._closed) return;
                                    var evt = { type: 'message', data: data, origin: global.location ? global.location.origin : '', target: peer };
                                    if (typeof peer.onmessage === 'function') { try { peer.onmessage(evt); } catch (_) {} }
                                    peer.dispatchEvent(evt);
                                });
                            });
                        };
                        global.BroadcastChannel.prototype.close = function() {
                            this._closed = true;
                            var list = __bcRegistry[this.name];
                            if (list) {
                                var idx = list.indexOf(this);
                                if (idx !== -1) list.splice(idx, 1);
                            }
                        };
                    }

                    if (global.navigator && typeof global.navigator.locks === 'undefined') {
                        var __lockQueues = {};
                        global.navigator.locks = {
                            request: function(name, optionsOrCallback, callbackArg) {
                                var key = String(name || '');
                                var opts = typeof optionsOrCallback === 'function' ? {} : (optionsOrCallback || {});
                                var cb = typeof optionsOrCallback === 'function' ? optionsOrCallback : callbackArg;
                                if (typeof cb !== 'function') return Promise.reject(new TypeError('Lock callback required'));
                                var mode = opts.mode || 'exclusive';
                                var prev = __lockQueues[key] || Promise.resolve();
                                var runLock = prev.then(function() {
                                    return Promise.resolve(cb({ name: key, mode: mode }));
                                }, function() {
                                    return Promise.resolve(cb({ name: key, mode: mode }));
                                });
                                __lockQueues[key] = runLock.then(function() {}, function() {});
                                return runLock;
                            },
                            query: function() {
                                return Promise.resolve({ held: [], pending: [] });
                            }
                        };
                    }

                    if (global.navigator && typeof global.navigator.storage === 'undefined') {
                        global.navigator.storage = {
                            estimate: function() {
                                return Promise.resolve({
                                    quota: 256 * 1024 * 1024,
                                    usage: 0,
                                    usageDetails: {}
                                });
                            },
                            persisted: function() {
                                return Promise.resolve(false);
                            },
                            persist: function() {
                                return Promise.resolve(false);
                            }
                        };
                    }

                    // Worker CacheStorage & Cache API (backed by canonical Android SQLite ExtensionCacheStore via caches.*)
                    if (typeof global.caches === 'undefined') {
                        function __cacheUrlFromReq(reqInput) {
                            var u = (reqInput && typeof reqInput === 'object' && reqInput.url) ? reqInput.url : String(reqInput || '');
                            return __resolveFetchUrl(u);
                        }
                        function __cacheEntryToResponse(entry) {
                            if (!entry) return undefined;
                            var bytes = __base64ToUint8(entry.bodyBase64 || '');
                            return new global.Response(bytes, {
                                status: entry.status || 200,
                                statusText: entry.statusText || 'OK',
                                headers: entry.headers || {}
                            });
                        }
                        function __createCacheInstance(cacheName) {
                            return {
                                match: function(request) {
                                    var resolved = __cacheUrlFromReq(request);
                                    return __callHost('caches.match', [{ cacheName: cacheName, url: resolved }]).then(function(res) {
                                        return (res && res.found) ? __cacheEntryToResponse(res.entry) : undefined;
                                    });
                                },
                                matchAll: function(request) {
                                    var payload = { cacheName: cacheName };
                                    if (request !== undefined && request !== null) payload.url = __cacheUrlFromReq(request);
                                    return __callHost('caches.matchAll', [payload]).then(function(res) {
                                        var items = (res && Array.isArray(res.items)) ? res.items : [];
                                        return items.map(__cacheEntryToResponse);
                                    });
                                },
                                put: function(request, response) {
                                    var resolved = __cacheUrlFromReq(request);
                                    var cloned = response.clone();
                                    return cloned.arrayBuffer().then(function(buf) {
                                        var hdrs = {};
                                        if (cloned.headers && typeof cloned.headers.forEach === 'function') {
                                            cloned.headers.forEach(function(v, k) { hdrs[k] = v; });
                                        }
                                        return __callHost('caches.put', [{
                                            cacheName: cacheName,
                                            url: resolved,
                                            status: cloned.status || 200,
                                            statusText: cloned.statusText || 'OK',
                                            headers: hdrs,
                                            bodyBase64: __uint8ToBase64(new Uint8Array(buf))
                                        }]);
                                    }).then(function() {});
                                },
                                add: function(request) {
                                    var selfCache = this;
                                    return global.fetch(request).then(function(resp) {
                                        if (!resp.ok) throw new TypeError('Cache.add failed with status ' + resp.status);
                                        return selfCache.put(request, resp);
                                    });
                                },
                                addAll: function(requests) {
                                    var selfCache = this;
                                    return Promise.all((requests || []).map(function(r) { return selfCache.add(r); })).then(function() {});
                                },
                                delete: function(request) {
                                    var resolved = __cacheUrlFromReq(request);
                                    return __callHost('caches.delete', [{ cacheName: cacheName, url: resolved }]).then(function(res) {
                                        return !!(res && res.deleted);
                                    });
                                },
                                keys: function(request) {
                                    var payload = { cacheName: cacheName };
                                    if (request !== undefined && request !== null) payload.url = __cacheUrlFromReq(request);
                                    return __callHost('caches.entryKeys', [payload]).then(function(urls) {
                                        return (Array.isArray(urls) ? urls : []).map(function(u) { return new global.Request(u); });
                                    });
                                }
                            };
                        }
                        global.caches = {
                            open: function(cacheName) {
                                var k = String(cacheName || '');
                                return __callHost('caches.open', [{ cacheName: k }]).then(function() {
                                    return __createCacheInstance(k);
                                });
                            },
                            has: function(cacheName) {
                                return __callHost('caches.has', [{ cacheName: String(cacheName || '') }]).then(function(res) {
                                    return !!(res && res.exists);
                                });
                            },
                            keys: function() {
                                return __callHost('caches.keys', [{}]).then(function(res) {
                                    return Array.isArray(res) ? res : [];
                                });
                            },
                            delete: function(cacheName) {
                                return __callHost('caches.deleteCache', [{ cacheName: String(cacheName || '') }]).then(function(res) {
                                    return !!(res && res.deleted);
                                });
                            },
                            match: function(request, options) {
                                var payload = { url: __cacheUrlFromReq(request) };
                                if (options && options.cacheName) payload.cacheName = String(options.cacheName);
                                return __callHost('caches.matchGlobal', [payload]).then(function(res) {
                                    return (res && res.found) ? __cacheEntryToResponse(res.entry) : undefined;
                                });
                            }
                        };
                    }

                    // Worker IndexedDB shim (IDBFactory, IDBRequest, IDBOpenDBRequest, IDBDatabase, IDBTransaction, IDBKeyRange, object stores, indexes, cursors)
                    if (typeof global.indexedDB === 'undefined') {
                        function __idbAttachEventTarget(obj) {
                            var listeners = {};
                            obj.addEventListener = function(type, fn) {
                                if (typeof fn !== 'function') return;
                                var t = String(type);
                                if (!listeners[t]) listeners[t] = [];
                                if (listeners[t].indexOf(fn) === -1) listeners[t].push(fn);
                            };
                            obj.removeEventListener = function(type, fn) {
                                var t = String(type);
                                var list = listeners[t];
                                if (!list) return;
                                var idx = list.indexOf(fn);
                                if (idx !== -1) list.splice(idx, 1);
                            };
                            obj.dispatchEvent = function(evt) {
                                if (!evt || !evt.type) return true;
                                var t = String(evt.type);
                                var handler = obj['on' + t];
                                if (typeof handler === 'function') {
                                    try { handler.call(obj, evt); } catch (e) { console.error(e); }
                                }
                                var list = listeners[t];
                                if (list && list.length) {
                                    var snap = list.slice();
                                    for (var i = 0; i < snap.length; i++) {
                                        try { snap[i].call(obj, evt); } catch (e) { console.error(e); }
                                    }
                                }
                                return true;
                            };
                            return obj;
                        }
                        if (typeof global.IDBRequest === 'undefined') {
                            global.IDBRequest = function IDBRequest() {
                                this.result = undefined;
                                this.error = null;
                                this.readyState = 'pending';
                                this.onsuccess = null;
                                this.onerror = null;
                                this.source = null;
                                this.transaction = null;
                                __idbAttachEventTarget(this);
                            };
                        }
                        if (typeof global.IDBOpenDBRequest === 'undefined') {
                            global.IDBOpenDBRequest = function IDBOpenDBRequest() {
                                global.IDBRequest.call(this);
                                this.onupgradeneeded = null;
                                this.onblocked = null;
                            };
                            global.IDBOpenDBRequest.prototype = Object.create(global.IDBRequest.prototype);
                            global.IDBOpenDBRequest.prototype.constructor = global.IDBOpenDBRequest;
                        }
                        if (typeof global.IDBDatabase === 'undefined') {
                            global.IDBDatabase = function IDBDatabase() { __idbAttachEventTarget(this); };
                            ['createObjectStore', 'deleteObjectStore', 'transaction', 'close'].forEach(function(m) {
                                global.IDBDatabase.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBDatabase.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBTransaction === 'undefined') {
                            global.IDBTransaction = function IDBTransaction() { __idbAttachEventTarget(this); };
                            ['objectStore', 'abort', 'commit'].forEach(function(m) {
                                global.IDBTransaction.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBTransaction.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBObjectStore === 'undefined') {
                            global.IDBObjectStore = function IDBObjectStore() {};
                            ['add', 'clear', 'count', 'createIndex', 'delete', 'deleteIndex', 'get', 'getAll', 'getAllKeys', 'getKey', 'index', 'openCursor', 'openKeyCursor', 'put'].forEach(function(m) {
                                global.IDBObjectStore.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBObjectStore.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBIndex === 'undefined') {
                            global.IDBIndex = function IDBIndex() {};
                            ['count', 'get', 'getAll', 'getAllKeys', 'getKey', 'openCursor', 'openKeyCursor'].forEach(function(m) {
                                global.IDBIndex.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBIndex.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBCursor === 'undefined') {
                            global.IDBCursor = function IDBCursor() {};
                            ['advance', 'continue', 'continuePrimaryKey', 'delete', 'update'].forEach(function(m) {
                                global.IDBCursor.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBCursor.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBCursorWithValue === 'undefined') {
                            global.IDBCursorWithValue = function IDBCursorWithValue() {};
                            global.IDBCursorWithValue.prototype = Object.create(global.IDBCursor.prototype);
                            global.IDBCursorWithValue.prototype.constructor = global.IDBCursorWithValue;
                        }
                        if (typeof global.IDBFactory === 'undefined') {
                            global.IDBFactory = function IDBFactory() {};
                            ['open', 'deleteDatabase', 'databases', 'cmp'].forEach(function(m) {
                                global.IDBFactory.prototype[m] = function() {
                                    throw new global.DOMException('Illegal invocation: IDBFactory.' + m, 'InvalidStateError');
                                };
                            });
                        }
                        if (typeof global.IDBVersionChangeEvent === 'undefined') {
                            global.IDBVersionChangeEvent = function IDBVersionChangeEvent(type, init) {
                                this.type = String(type || 'versionchange');
                                this.oldVersion = init && init.oldVersion !== undefined ? init.oldVersion : 0;
                                this.newVersion = init && init.newVersion !== undefined ? init.newVersion : null;
                                this.target = null;
                            };
                        }
                        function __makeDOMStringList(items) {
                            var list = Array.isArray(items) ? items.slice() : [];
                            list.contains = function(name) { return list.indexOf(String(name)) !== -1; };
                            list.item = function(idx) { return (idx >= 0 && idx < list.length) ? list[idx] : null; };
                            return list;
                        }
                        function __idbCmp(a, b) {
                            if (a === b) return 0;
                            function typeRank(v) {
                                if (typeof v === 'number') return 1;
                                if (v instanceof Date) return 2;
                                if (typeof v === 'string') return 3;
                                if (v instanceof ArrayBuffer || ArrayBuffer.isView(v)) return 4;
                                if (Array.isArray(v)) return 5;
                                return 0;
                            }
                            var ra = typeRank(a), rb = typeRank(b);
                            if (ra !== rb) return ra < rb ? -1 : 1;
                            if (a instanceof Date) return a.getTime() < b.getTime() ? -1 : 1;
                            if (Array.isArray(a)) {
                                var min = Math.min(a.length, b.length);
                                for (var i = 0; i < min; i++) {
                                    var c = __idbCmp(a[i], b[i]);
                                    if (c !== 0) return c;
                                }
                                return a.length < b.length ? -1 : (a.length > b.length ? 1 : 0);
                            }
                            return a < b ? -1 : 1;
                        }
                        function __idbSerializeQuery(query) {
                            if (query === undefined || query === null) return { all: true };
                            if (query && query._isIdbKeyRange) {
                                return {
                                    type: 'range',
                                    lower: query.lower !== undefined ? __orionScEncode(query.lower) : null,
                                    upper: query.upper !== undefined ? __orionScEncode(query.upper) : null,
                                    lowerOpen: !!query.lowerOpen,
                                    upperOpen: !!query.upperOpen
                                };
                            }
                            return { type: 'key', key: __orionScEncode(query) };
                        }
                        function __idbToDomError(err) {
                            var msg = (err && err.message) ? String(err.message) : String(err || 'UnknownError');
                            var m = msg.match(/^(ConstraintError|NotFoundError|DataError|VersionError|TypeError|InvalidStateError|ReadOnlyError):\s*/);
                            if (m) return new global.DOMException(msg.slice(m[0].length), m[1]);
                            return err instanceof Error ? err : new global.DOMException(msg, 'UnknownError');
                        }
                        global.IDBKeyRange = {
                            only: function(v) { return { _isIdbKeyRange: true, lower: v, upper: v, lowerOpen: false, upperOpen: false, includes: function(k) { return __idbCmp(k, v) === 0; } }; },
                            lowerBound: function(l, open) { return { _isIdbKeyRange: true, lower: l, upper: undefined, lowerOpen: !!open, upperOpen: false, includes: function(k) { var c = __idbCmp(k, l); return open ? c > 0 : c >= 0; } }; },
                            upperBound: function(u, open) { return { _isIdbKeyRange: true, lower: undefined, upper: u, lowerOpen: false, upperOpen: !!open, includes: function(k) { var c = __idbCmp(k, u); return open ? c < 0 : c <= 0; } }; },
                            bound: function(l, u, lOpen, uOpen) {
                                return {
                                    _isIdbKeyRange: true,
                                    lower: l, upper: u, lowerOpen: !!lOpen, upperOpen: !!uOpen,
                                    includes: function(k) {
                                        var cl = __idbCmp(k, l);
                                        var cu = __idbCmp(k, u);
                                        return (lOpen ? cl > 0 : cl >= 0) && (uOpen ? cu < 0 : cu <= 0);
                                    }
                                };
                            }
                        };
                        function __idbTxReq(tx, execPromiseFn) {
                            if (tx && (tx._completed || tx._aborted)) {
                                throw new global.DOMException('The transaction has already finished.', 'TransactionInactiveError');
                            }
                            var req = new global.IDBRequest();
                            req.transaction = tx || null;
                            if (tx) tx._pendingOps++;
                            var run = function() {
                                if (tx && tx._aborted) {
                                    var abortErr = new global.DOMException('The transaction was aborted.', 'AbortError');
                                    req.error = abortErr;
                                    req.readyState = 'done';
                                    req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                    tx._opDone();
                                    return Promise.resolve();
                                }
                                return Promise.resolve().then(execPromiseFn).then(function(val) {
                                    req.result = val;
                                    req.readyState = 'done';
                                    if (tx) tx._inDispatch++;
                                    try {
                                        req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                    } finally {
                                        if (tx) { tx._inDispatch--; tx._opDone(); }
                                    }
                                }).catch(function(err) {
                                    var domErr = __idbToDomError(err);
                                    req.error = domErr;
                                    req.readyState = 'done';
                                    if (tx) {
                                        tx._hadError = domErr;
                                        tx._inDispatch++;
                                    }
                                    try {
                                        req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                    } finally {
                                        if (tx) { tx._inDispatch--; tx._opDone(); }
                                    }
                                });
                            };
                            if (tx && typeof tx._enqueue === 'function') {
                                tx._enqueue(run);
                            } else {
                                run();
                            }
                            return req;
                        }
                        function __idbCursorReq(tx, dbName, storeName, indexName, query, direction, withValue) {
                            if (tx && (tx._completed || tx._aborted)) {
                                throw new global.DOMException('The transaction has already finished.', 'TransactionInactiveError');
                            }
                            var req = new global.IDBRequest();
                            req.transaction = tx || null;
                            if (tx) tx._pendingOps++;
                            var entries = null;
                            var idx = 0;
                            function emit() {
                                if (idx >= entries.length) {
                                    req.result = null;
                                    req.readyState = 'done';
                                    if (tx) tx._inDispatch++;
                                    try {
                                        req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                    } finally {
                                        if (tx) { tx._inDispatch--; tx._opDone(); }
                                    }
                                    return;
                                }
                                var rec = entries[idx];
                                var cur = Object.create(withValue ? global.IDBCursorWithValue.prototype : global.IDBCursor.prototype);
                                cur.key = __orionScDecode(rec.key);
                                cur.primaryKey = __orionScDecode(rec.primaryKey);
                                cur.direction = direction || 'next';
                                if (withValue) cur.value = __orionScDecode(rec.value);
                                var continued = false;
                                cur.continue = function() {
                                    continued = true;
                                    idx++;
                                    Promise.resolve().then(emit);
                                };
                                cur.advance = function(n) {
                                    continued = true;
                                    idx += Math.max(1, Number(n) || 1);
                                    Promise.resolve().then(emit);
                                };
                                req.result = cur;
                                req.readyState = 'done';
                                if (tx) tx._inDispatch++;
                                try {
                                    req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                } finally {
                                    if (tx) {
                                        tx._inDispatch--;
                                        if (!continued) {
                                            tx._opDone();
                                        }
                                    }
                                }
                            }
                            var run = function() {
                                var payload = {
                                    dbName: dbName,
                                    storeName: storeName,
                                    query: __idbSerializeQuery(query),
                                    direction: direction || 'next'
                                };
                                if (indexName) payload.indexName = indexName;
                                return __callHost('indexeddb.cursor', [payload]).then(function(res) {
                                    entries = (res && Array.isArray(res.entries)) ? res.entries : [];
                                    emit();
                                }).catch(function(err) {
                                    var domErr = __idbToDomError(err);
                                    req.error = domErr;
                                    req.readyState = 'done';
                                    if (tx) {
                                        tx._hadError = domErr;
                                        tx._inDispatch++;
                                    }
                                    try {
                                        req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                    } finally {
                                        if (tx) { tx._inDispatch--; tx._opDone(); }
                                    }
                                });
                            };
                            if (tx && typeof tx._enqueue === 'function') {
                                tx._enqueue(run);
                            } else {
                                run();
                            }
                            return req;
                        }
                        function __makeStoreWrapper(dbName, storeMeta, tx) {
                            function wrapIndex(idxMeta) {
                                var idxObj = Object.create(global.IDBIndex.prototype);
                                idxObj.name = idxMeta.name;
                                idxObj.keyPath = idxMeta.keyPath;
                                idxObj.unique = !!idxMeta.unique;
                                idxObj.multiEntry = !!idxMeta.multiEntry;
                                idxObj.get = function(key) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.get', [{
                                            dbName: dbName, storeName: storeMeta.name, indexName: idxMeta.name,
                                            query: __idbSerializeQuery(key)
                                        }]).then(function(res) { return (res && res.found) ? __orionScDecode(res.value) : undefined; });
                                    });
                                };
                                idxObj.getKey = function(key) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.getKey', [{
                                            dbName: dbName, storeName: storeMeta.name, indexName: idxMeta.name,
                                            query: __idbSerializeQuery(key)
                                        }]).then(function(res) { return (res && res.found) ? __orionScDecode(res.primaryKey) : undefined; });
                                    });
                                };
                                idxObj.getAll = function(query, count) {
                                    return __idbTxReq(tx, function() {
                                        var p = { dbName: dbName, storeName: storeMeta.name, indexName: idxMeta.name, query: __idbSerializeQuery(query) };
                                        if (count !== undefined && count !== null) p.count = Number(count);
                                        return __callHost('indexeddb.getAll', [p]).then(function(res) {
                                            var raw = res && res.items;
                                            return raw ? __orionScDecode(raw) : [];
                                        });
                                    });
                                };
                                idxObj.getAllKeys = function(query, count) {
                                    return __idbTxReq(tx, function() {
                                        var p = { dbName: dbName, storeName: storeMeta.name, indexName: idxMeta.name, query: __idbSerializeQuery(query) };
                                        if (count !== undefined && count !== null) p.count = Number(count);
                                        return __callHost('indexeddb.getAllKeys', [p]).then(function(res) {
                                            var raw = res && res.items;
                                            return raw ? __orionScDecode(raw) : [];
                                        });
                                    });
                                };
                                idxObj.count = function(query) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.count', [{
                                            dbName: dbName, storeName: storeMeta.name, indexName: idxMeta.name,
                                            query: __idbSerializeQuery(query)
                                        }]).then(function(res) { return (res && res.count) || 0; });
                                    });
                                };
                                idxObj.openCursor = function(query, direction) {
                                    return __idbCursorReq(tx, dbName, storeMeta.name, idxMeta.name, query, direction, true);
                                };
                                idxObj.openKeyCursor = function(query, direction) {
                                    return __idbCursorReq(tx, dbName, storeMeta.name, idxMeta.name, query, direction, false);
                                };
                                return idxObj;
                            }
                            var storeObj = Object.create(global.IDBObjectStore.prototype);
                            Object.assign(storeObj, {
                                name: storeMeta.name,
                                keyPath: storeMeta.keyPath !== undefined ? storeMeta.keyPath : null,
                                autoIncrement: !!storeMeta.autoIncrement,
                                transaction: tx || null,
                                createIndex: function(name, keyPath, opts) {
                                    var iName = String(name);
                                    if (storeMeta.indexes[iName]) {
                                        throw new global.DOMException('Index already exists: ' + iName, 'ConstraintError');
                                    }
                                    var meta = {
                                        name: iName,
                                        keyPath: keyPath,
                                        unique: !!(opts && opts.unique),
                                        multiEntry: !!(opts && opts.multiEntry)
                                    };
                                    storeMeta.indexes[iName] = meta;
                                    if (tx && typeof tx._enqueue === 'function') {
                                        tx._enqueue(function() {
                                            return __callHost('indexeddb.createIndex', [{
                                                dbName: dbName,
                                                storeName: storeMeta.name,
                                                indexName: iName,
                                                keyPath: keyPath,
                                                unique: meta.unique,
                                                multiEntry: meta.multiEntry
                                            }]).catch(function(err) { tx._hadError = __idbToDomError(err); });
                                        });
                                    }
                                    return wrapIndex(meta);
                                },
                                deleteIndex: function(name) {
                                    var iName = String(name);
                                    if (!storeMeta.indexes[iName]) {
                                        throw new global.DOMException('Index not found: ' + iName, 'NotFoundError');
                                    }
                                    delete storeMeta.indexes[iName];
                                    if (tx && typeof tx._enqueue === 'function') {
                                        tx._enqueue(function() {
                                            return __callHost('indexeddb.deleteIndex', [{
                                                dbName: dbName,
                                                storeName: storeMeta.name,
                                                indexName: iName
                                            }]).catch(function(err) { tx._hadError = __idbToDomError(err); });
                                        });
                                    }
                                },
                                index: function(name) {
                                    var def = storeMeta.indexes[String(name)];
                                    if (!def) throw new global.DOMException('Index not found: ' + name, 'NotFoundError');
                                    return wrapIndex(def);
                                },
                                put: function(value, explicitKey) {
                                    if (tx && tx.mode === 'readonly') {
                                        throw new global.DOMException('The operation failed because the requested database object could not be found in this readonly transaction.', 'ReadOnlyError');
                                    }
                                    var encodedVal = __orionScEncode(value);
                                    var encodedKey = explicitKey !== undefined ? __orionScEncode(explicitKey) : undefined;
                                    return __idbTxReq(tx, function() {
                                        var p = {
                                            dbName: dbName,
                                            storeName: storeMeta.name,
                                            value: encodedVal,
                                            hasExplicitKey: explicitKey !== undefined
                                        };
                                        if (explicitKey !== undefined) p.key = encodedKey;
                                        return __callHost('indexeddb.put', [p]).then(function(res) { return res ? __orionScDecode(res.key) : undefined; });
                                    });
                                },
                                add: function(value, explicitKey) {
                                    if (tx && tx.mode === 'readonly') {
                                        throw new global.DOMException('The operation failed because the requested database object could not be found in this readonly transaction.', 'ReadOnlyError');
                                    }
                                    var encodedVal = __orionScEncode(value);
                                    var encodedKey = explicitKey !== undefined ? __orionScEncode(explicitKey) : undefined;
                                    return __idbTxReq(tx, function() {
                                        var p = {
                                            dbName: dbName,
                                            storeName: storeMeta.name,
                                            value: encodedVal,
                                            hasExplicitKey: explicitKey !== undefined
                                        };
                                        if (explicitKey !== undefined) p.key = encodedKey;
                                        return __callHost('indexeddb.add', [p]).then(function(res) { return res ? __orionScDecode(res.key) : undefined; });
                                    });
                                },
                                get: function(key) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.get', [{
                                            dbName: dbName, storeName: storeMeta.name,
                                            query: __idbSerializeQuery(key)
                                        }]).then(function(res) { return (res && res.found) ? __orionScDecode(res.value) : undefined; });
                                    });
                                },
                                getKey: function(key) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.getKey', [{
                                            dbName: dbName, storeName: storeMeta.name,
                                            query: __idbSerializeQuery(key)
                                        }]).then(function(res) { return (res && res.found) ? __orionScDecode(res.primaryKey) : undefined; });
                                    });
                                },
                                getAll: function(query, count) {
                                    return __idbTxReq(tx, function() {
                                        var p = { dbName: dbName, storeName: storeMeta.name, query: __idbSerializeQuery(query) };
                                        if (count !== undefined && count !== null) p.count = Number(count);
                                        return __callHost('indexeddb.getAll', [p]).then(function(res) {
                                            var raw = res && res.items;
                                            return raw ? __orionScDecode(raw) : [];
                                        });
                                    });
                                },
                                getAllKeys: function(query, count) {
                                    return __idbTxReq(tx, function() {
                                        var p = { dbName: dbName, storeName: storeMeta.name, query: __idbSerializeQuery(query) };
                                        if (count !== undefined && count !== null) p.count = Number(count);
                                        return __callHost('indexeddb.getAllKeys', [p]).then(function(res) {
                                            var raw = res && res.items;
                                            return raw ? __orionScDecode(raw) : [];
                                        });
                                    });
                                },
                                count: function(query) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.count', [{
                                            dbName: dbName, storeName: storeMeta.name,
                                            query: __idbSerializeQuery(query)
                                        }]).then(function(res) { return (res && res.count) || 0; });
                                    });
                                },
                                delete: function(key) {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.delete', [{
                                            dbName: dbName, storeName: storeMeta.name,
                                            query: __idbSerializeQuery(key)
                                        }]).then(function() { return undefined; });
                                    });
                                },
                                clear: function() {
                                    return __idbTxReq(tx, function() {
                                        return __callHost('indexeddb.clear', [{
                                            dbName: dbName, storeName: storeMeta.name
                                        }]).then(function() { return undefined; });
                                    });
                                },
                                openCursor: function(query, direction) {
                                    return __idbCursorReq(tx, dbName, storeMeta.name, null, query, direction, true);
                                },
                                openKeyCursor: function(query, direction) {
                                    return __idbCursorReq(tx, dbName, storeMeta.name, null, query, direction, false);
                                }
                            });
                            Object.defineProperty(storeObj, 'indexNames', {
                                get: function() { return __makeDOMStringList(Object.keys(storeMeta.indexes)); },
                                enumerable: true,
                                configurable: true
                            });
                            return storeObj;
                        }
                        var __idbOpenQueues = {};
                        global.indexedDB = Object.assign(Object.create(global.IDBFactory.prototype), {
                            cmp: __idbCmp,
                            databases: function() {
                                return __callHost('indexeddb.databases', [{}]).then(function(res) {
                                    return Array.isArray(res) ? res : [];
                                });
                            },
                            deleteDatabase: function(name) {
                                var req = new global.IDBOpenDBRequest();
                                __callHost('indexeddb.deleteDatabase', [{ dbName: String(name || '') }]).then(function() {
                                    req.result = undefined;
                                    req.readyState = 'done';
                                    req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                }).catch(function(err) {
                                    req.error = __idbToDomError(err);
                                    req.readyState = 'done';
                                    req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                });
                                return req;
                            },
                            open: function(name, version) {
                                var dbName = String(name || '');
                                var payload = { dbName: dbName };
                                if (version !== undefined) payload.version = Number(version);
                                var req = new global.IDBOpenDBRequest();
                                var prevOpen = __idbOpenQueues[dbName] || Promise.resolve();
                                var thisOpen = prevOpen.then(function() {
                                    return __callHost('indexeddb.open', [payload]).then(function(res) {
                                        return new Promise(function(resolveOpen) {
                                    var storesMap = {};
                                    var rawStores = (res && Array.isArray(res.stores)) ? res.stores : [];
                                    for (var i = 0; i < rawStores.length; i++) {
                                        var s = rawStores[i];
                                        var idxMap = {};
                                        var rawIdxs = Array.isArray(s.indexes) ? s.indexes : [];
                                        for (var j = 0; j < rawIdxs.length; j++) {
                                            var ix = rawIdxs[j];
                                            idxMap[ix.name] = {
                                                name: ix.name,
                                                keyPath: ix.keyPath,
                                                unique: !!ix.unique,
                                                multiEntry: !!ix.multiEntry
                                            };
                                        }
                                        storesMap[s.name] = {
                                            name: s.name,
                                            keyPath: s.keyPath !== undefined ? s.keyPath : null,
                                            autoIncrement: !!s.autoIncrement,
                                            indexes: idxMap
                                        };
                                    }
                                    var dbObj = Object.create(global.IDBDatabase.prototype);
                                    __idbAttachEventTarget(dbObj);
                                    dbObj.name = dbName;
                                    dbObj.version = (res && res.version) || 1;
                                    Object.defineProperty(dbObj, 'objectStoreNames', {
                                        get: function() { return __makeDOMStringList(Object.keys(storesMap)); },
                                        enumerable: true,
                                        configurable: true
                                    });
                                    dbObj.transaction = function(storeNames, mode) {
                                        var names = Array.isArray(storeNames) ? storeNames.slice() : [storeNames];
                                        var tx = Object.create(global.IDBTransaction.prototype);
                                        __idbAttachEventTarget(tx);
                                        tx.mode = mode || 'readonly';
                                        tx.db = dbObj;
                                        tx.objectStoreNames = __makeDOMStringList(names);
                                        tx.error = null;
                                        tx._hadError = null;
                                        tx._queue = Promise.resolve();
                                        tx._pendingOps = 0;
                                        tx._inDispatch = 0;
                                        tx._completed = false;
                                        tx._aborted = false;
                                        tx._finishScheduled = false;
                                        tx._scheduleFinish = function() {
                                            if (tx.mode === 'versionchange' || tx._completed || tx._aborted || tx._finishScheduled) return;
                                            tx._finishScheduled = true;
                                            global.setTimeout(function() {
                                                tx._finishScheduled = false;
                                                if (tx._completed || tx._aborted) return;
                                                if (tx._pendingOps > 0 || tx._inDispatch > 0) return;
                                                tx._completed = true;
                                                if (tx._hadError) {
                                                    tx.error = tx._hadError;
                                                    tx.dispatchEvent({ type: 'error', target: tx, currentTarget: tx });
                                                } else {
                                                    tx.dispatchEvent({ type: 'complete', target: tx, currentTarget: tx });
                                                }
                                            }, 0);
                                        };
                                        tx._opDone = function() {
                                            if (tx._pendingOps > 0) tx._pendingOps--;
                                            if (tx._pendingOps === 0 && tx._inDispatch === 0) {
                                                tx._scheduleFinish();
                                            }
                                        };
                                        tx._enqueue = function(fn) {
                                            tx._queue = tx._queue.then(fn, fn);
                                            return tx._queue;
                                        };
                                        tx.oncomplete = null;
                                        tx.onerror = null;
                                        tx.onabort = null;
                                        tx.commit = function() {
                                            tx._scheduleFinish();
                                        };
                                        tx.abort = function() {
                                            if (tx._completed || tx._aborted) return;
                                            tx._aborted = true;
                                            tx._completed = true;
                                            if (!tx.error) tx.error = new global.DOMException('The transaction was aborted.', 'AbortError');
                                            tx.dispatchEvent({ type: 'abort', target: tx, currentTarget: tx });
                                        };
                                        tx.objectStore = function(sName) {
                                            if (tx._completed || tx._aborted) {
                                                throw new global.DOMException('The transaction has already finished.', 'InvalidStateError');
                                            }
                                            var def = storesMap[String(sName)];
                                            if (!def) throw new global.DOMException('ObjectStore not found: ' + sName, 'NotFoundError');
                                            return __makeStoreWrapper(dbName, def, tx);
                                        };
                                        tx._finish = tx._scheduleFinish;
                                        if (tx.mode !== 'versionchange') tx._scheduleFinish();
                                        return tx;
                                    };
                                    dbObj.createObjectStore = function(sName, opts) {
                                        var nameStr = String(sName);
                                        if (storesMap[nameStr]) {
                                            throw new global.DOMException('ObjectStore already exists: ' + nameStr, 'ConstraintError');
                                        }
                                        var meta = {
                                            name: nameStr,
                                            keyPath: (opts && opts.keyPath !== undefined) ? opts.keyPath : null,
                                            autoIncrement: !!(opts && opts.autoIncrement),
                                            indexes: {}
                                        };
                                        storesMap[nameStr] = meta;
                                        var activeTx = req.transaction;
                                        if (activeTx && typeof activeTx._enqueue === 'function') {
                                            activeTx._enqueue(function() {
                                                return __callHost('indexeddb.createObjectStore', [{
                                                    dbName: dbName,
                                                    storeName: nameStr,
                                                    keyPath: meta.keyPath,
                                                    autoIncrement: meta.autoIncrement
                                                }]).catch(function(err) { activeTx._hadError = __idbToDomError(err); });
                                            });
                                        }
                                        return __makeStoreWrapper(dbName, meta, activeTx);
                                    };
                                    dbObj.deleteObjectStore = function(sName) {
                                        var nameStr = String(sName);
                                        if (!storesMap[nameStr]) {
                                            throw new global.DOMException('ObjectStore not found: ' + nameStr, 'NotFoundError');
                                        }
                                        delete storesMap[nameStr];
                                        var activeTx = req.transaction;
                                        if (activeTx && typeof activeTx._enqueue === 'function') {
                                            activeTx._enqueue(function() {
                                                return __callHost('indexeddb.deleteObjectStore', [{
                                                    dbName: dbName,
                                                    storeName: nameStr
                                                }]).catch(function(err) { activeTx._hadError = __idbToDomError(err); });
                                            });
                                        }
                                    };
                                    dbObj.close = function() {};
                                    req.result = dbObj;
                                    req.readyState = 'done';
                                    if (res && res.upgraded) {
                                        var upgTx = dbObj.transaction(Object.keys(storesMap), 'versionchange');
                                        req.transaction = upgTx;
                                        var upgEvt = new global.IDBVersionChangeEvent('upgradeneeded', {
                                            oldVersion: res.oldVersion || 0,
                                            newVersion: res.version || 1
                                        });
                                        upgEvt.target = req;
                                        upgEvt.currentTarget = req;
                                        req.dispatchEvent(upgEvt);
                                        // Flush all schema & seed operations queued during onupgradeneeded, then commit DB version
                                        upgTx._queue.then(function() {
                                            if (upgTx._hadError) {
                                                req.transaction = null;
                                                upgTx.error = upgTx._hadError;
                                                upgTx.dispatchEvent({ type: 'error', target: upgTx, currentTarget: upgTx });
                                                req.error = upgTx._hadError;
                                                req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                                resolveOpen();
                                                return;
                                            }
                                            return __callHost('indexeddb.commitUpgrade', [{
                                                dbName: dbName,
                                                version: res.version || 1
                                            }]).then(function() {
                                                req.transaction = null;
                                                upgTx.dispatchEvent({ type: 'complete', target: upgTx, currentTarget: upgTx });
                                                req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                                resolveOpen();
                                            }).catch(function(err) {
                                                var domErr = __idbToDomError(err);
                                                req.transaction = null;
                                                upgTx.error = domErr;
                                                upgTx.dispatchEvent({ type: 'error', target: upgTx, currentTarget: upgTx });
                                                req.error = domErr;
                                                req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                                resolveOpen();
                                            });
                                        });
                                    } else {
                                        req.dispatchEvent({ type: 'success', target: req, currentTarget: req });
                                        resolveOpen();
                                    }
                                    }); // new Promise(resolveOpen)
                                    }).catch(function(err) {
                                        req.error = __idbToDomError(err);
                                        req.readyState = 'done';
                                        req.dispatchEvent({ type: 'error', target: req, currentTarget: req });
                                    });
                                });
                                __idbOpenQueues[dbName] = thisOpen.then(function() {
                                    if (__idbOpenQueues[dbName] === thisOpen) delete __idbOpenQueues[dbName];
                                }, function() {
                                    if (__idbOpenQueues[dbName] === thisOpen) delete __idbOpenQueues[dbName];
                                });
                                return req;
                            }
                        });
                    }

                    // 9a. Additional Web Platform APIs (URLPattern, EventSource, FileReader, OffscreenCanvas/ImageBitmap honest guards)
                    if (typeof global.URLPattern === 'undefined') {
                        global.URLPattern = function URLPattern(input, baseURL) {
                            var spec = {};
                            if (typeof input === 'string') {
                                var raw = input.trim();
                                var baseStr = baseURL ? String(baseURL) : undefined;
                                var schemeIdx = raw.indexOf('://');
                                if (schemeIdx >= 0) {
                                    spec.protocol = raw.slice(0, schemeIdx);
                                    var rest = raw.slice(schemeIdx + 3);
                                    var hashIdx = rest.indexOf('#');
                                    if (hashIdx >= 0) { spec.hash = rest.slice(hashIdx + 1); rest = rest.slice(0, hashIdx); }
                                    var qIdx = rest.indexOf('?');
                                    if (qIdx >= 0) { spec.search = rest.slice(qIdx + 1); rest = rest.slice(0, qIdx); }
                                    var slashIdx = rest.indexOf('/');
                                    var hostPart = slashIdx >= 0 ? rest.slice(0, slashIdx) : rest;
                                    spec.pathname = slashIdx >= 0 ? rest.slice(slashIdx) : '*';
                                    var portIdx = hostPart.lastIndexOf(':');
                                    if (portIdx >= 0 && hostPart.indexOf(']') < portIdx) {
                                        spec.hostname = hostPart.slice(0, portIdx);
                                        spec.port = hostPart.slice(portIdx + 1);
                                    } else {
                                        spec.hostname = hostPart;
                                    }
                                } else {
                                    spec.pathname = raw || '*';
                                    if (baseStr && typeof global.URL === 'function') {
                                        try {
                                            var bu = new global.URL(baseStr);
                                            spec.protocol = bu.protocol.replace(':', '');
                                            spec.hostname = bu.hostname;
                                            spec.port = bu.port;
                                        } catch (_) {}
                                    }
                                }
                            } else if (input && typeof input === 'object') {
                                spec = input;
                            }
                            this.protocol = spec.protocol !== undefined ? String(spec.protocol) : '*';
                            this.username = spec.username !== undefined ? String(spec.username) : '*';
                            this.password = spec.password !== undefined ? String(spec.password) : '*';
                            this.hostname = spec.hostname !== undefined ? String(spec.hostname) : '*';
                            this.port = spec.port !== undefined ? String(spec.port) : '*';
                            this.pathname = spec.pathname !== undefined ? String(spec.pathname) : '*';
                            this.search = spec.search !== undefined ? String(spec.search) : '*';
                            this.hash = spec.hash !== undefined ? String(spec.hash) : '*';
                        };
                        function __urlPatternToRegex(pat) {
                            var groups = [];
                            var s = String(pat || '*');
                            if (s === '*') return { re: /^.*$/, groups: groups };
                            var out = '^';
                            for (var i = 0; i < s.length; i++) {
                                var ch = s[i];
                                if (ch === '*') { out += '(.*)'; groups.push(String(groups.length)); }
                                else if (ch === ':') {
                                    var j = i + 1;
                                    while (j < s.length && /[A-Za-z0-9_]/.test(s[j])) j++;
                                    if (j > i + 1) {
                                        groups.push(s.slice(i + 1, j));
                                        out += '([^/?#]+)';
                                        i = j - 1;
                                    } else {
                                        out += '\\:';
                                    }
                                } else {
                                    out += ch.replace(/[.+?^\u0024{}()|[\]\\]/g, '\\\u0024&');
                                }
                            }
                            out += '\u0024';
                            return { re: new RegExp(out), groups: groups };
                        }
                        global.URLPattern.prototype.exec = function(input, baseURL) {
                            var u;
                            try {
                                if (typeof input === 'string') {
                                    u = baseURL ? new global.URL(input, baseURL) : new global.URL(input);
                                } else if (input && typeof input === 'object') {
                                    var p = (input.protocol && input.protocol !== '*') ? input.protocol.replace(':', '') + ':' : 'https:';
                                    var h = (input.hostname && input.hostname !== '*') ? input.hostname : 'example.com';
                                    var pt = (input.port && input.port !== '*') ? ':' + input.port : '';
                                    var pn = (input.pathname && input.pathname !== '*') ? input.pathname : '/';
                                    var sr = (input.search && input.search !== '*') ? (input.search.charAt(0) === '?' ? input.search : '?' + input.search) : '';
                                    var hs = (input.hash && input.hash !== '*') ? (input.hash.charAt(0) === '#' ? input.hash : '#' + input.hash) : '';
                                    u = new global.URL(p + '//' + h + pt + pn + sr + hs);
                                } else {
                                    return null;
                                }
                            } catch (_) {
                                return null;
                            }
                            var fields = [
                                ['protocol', u.protocol.replace(':', '')],
                                ['username', u.username],
                                ['password', u.password],
                                ['hostname', u.hostname],
                                ['port', u.port],
                                ['pathname', u.pathname],
                                ['search', u.search.replace(/^\?/, '')],
                                ['hash', u.hash.replace(/^#/, '')]
                            ];
                            var out = { inputs: baseURL ? [input, baseURL] : [input] };
                            for (var fi = 0; fi < fields.length; fi++) {
                                var key = fields[fi][0];
                                var val = fields[fi][1];
                                var compiled = __urlPatternToRegex(this[key]);
                                var m = compiled.re.exec(val);
                                if (!m) return null;
                                var grp = {};
                                for (var gi = 0; gi < compiled.groups.length; gi++) {
                                    grp[compiled.groups[gi]] = m[gi + 1];
                                }
                                out[key] = { input: val, groups: grp };
                            }
                            return out;
                        };
                        global.URLPattern.prototype.test = function(input, baseURL) {
                            return this.exec(input, baseURL) !== null;
                        };
                    }

                    if (typeof global.FileReader === 'undefined') {
                        global.FileReader = function FileReader() {
                            this.readyState = 0;
                            this.result = null;
                            this.error = null;
                            this.onloadstart = null;
                            this.onprogress = null;
                            this.onload = null;
                            this.onerror = null;
                            this.onabort = null;
                            this.onloadend = null;
                            this._listeners = {};
                            this._aborted = false;
                        };
                        global.FileReader.EMPTY = 0;
                        global.FileReader.LOADING = 1;
                        global.FileReader.DONE = 2;
                        global.FileReader.prototype.addEventListener = function(type, fn) {
                            if (typeof fn !== 'function') return;
                            var t = String(type);
                            if (!this._listeners[t]) this._listeners[t] = [];
                            if (this._listeners[t].indexOf(fn) === -1) this._listeners[t].push(fn);
                        };
                        global.FileReader.prototype.removeEventListener = function(type, fn) {
                            var list = this._listeners[String(type)];
                            if (!list) return;
                            var idx = list.indexOf(fn);
                            if (idx !== -1) list.splice(idx, 1);
                        };
                        global.FileReader.prototype.dispatchEvent = function(evt) {
                            if (!evt || !evt.type) return true;
                            var h = this['on' + evt.type];
                            if (typeof h === 'function') { try { h.call(this, evt); } catch (e) { console.error(e); } }
                            var list = this._listeners[evt.type];
                            if (list) list.slice().forEach(function(fn) { try { fn.call(this, evt); } catch (e) { console.error(e); } }, this);
                            return true;
                        };
                        global.FileReader.prototype.abort = function() {
                            this._aborted = true;
                            this.readyState = 2;
                            this.dispatchEvent({ type: 'abort', target: this });
                            this.dispatchEvent({ type: 'loadend', target: this });
                        };
                        global.FileReader.prototype._read = function(blob, mode, encoding) {
                            var self = this;
                            self._aborted = false;
                            self.readyState = 1;
                            self.error = null;
                            self.dispatchEvent({ type: 'loadstart', target: self });
                            var bufPromise = (blob && typeof blob.arrayBuffer === 'function')
                                ? blob.arrayBuffer()
                                : Promise.resolve(blob instanceof ArrayBuffer ? blob : (ArrayBuffer.isView(blob) ? blob.buffer : new ArrayBuffer(0)));
                            Promise.resolve(bufPromise).then(function(ab) {
                                if (self._aborted) return;
                                var bytes = new Uint8Array(ab || new ArrayBuffer(0));
                                if (mode === 'arraybuffer') {
                                    self.result = ab;
                                } else if (mode === 'text') {
                                    self.result = (typeof global.TextDecoder === 'function')
                                        ? new global.TextDecoder(encoding || 'utf-8').decode(bytes)
                                        : String.fromCharCode.apply(null, Array.prototype.slice.call(bytes));
                                } else if (mode === 'binary') {
                                    var bin = '';
                                    for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
                                    self.result = bin;
                                } else if (mode === 'dataurl') {
                                    var b = '';
                                    for (var j = 0; j < bytes.length; j++) b += String.fromCharCode(bytes[j]);
                                    var mime = (blob && blob.type) ? blob.type : 'application/octet-stream';
                                    self.result = 'data:' + mime + ';base64,' + (typeof global.btoa === 'function' ? global.btoa(b) : '');
                                }
                                self.readyState = 2;
                                self.dispatchEvent({ type: 'load', target: self });
                                self.dispatchEvent({ type: 'loadend', target: self });
                            }).catch(function(err) {
                                if (self._aborted) return;
                                self.error = err;
                                self.readyState = 2;
                                self.dispatchEvent({ type: 'error', target: self });
                                self.dispatchEvent({ type: 'loadend', target: self });
                            });
                        };
                        global.FileReader.prototype.readAsText = function(blob, encoding) { this._read(blob, 'text', encoding); };
                        global.FileReader.prototype.readAsDataURL = function(blob) { this._read(blob, 'dataurl'); };
                        global.FileReader.prototype.readAsArrayBuffer = function(blob) { this._read(blob, 'arraybuffer'); };
                        global.FileReader.prototype.readAsBinaryString = function(blob) { this._read(blob, 'binary'); };
                    }

                    if (typeof global.EventSource === 'undefined') {
                        global.EventSource = function EventSource(url, init) {
                            this.url = String(url || '');
                            this.withCredentials = !!(init && init.withCredentials);
                            this.readyState = 0;
                            this.onopen = null;
                            this.onmessage = null;
                            this.onerror = null;
                            this._listeners = {};
                            this._closed = false;
                            this._abortCtrl = (typeof global.AbortController === 'function') ? new global.AbortController() : null;
                            var self = this;
                            if (typeof global.fetch === 'function') {
                                var opts = { headers: { Accept: 'text/event-stream' } };
                                if (self._abortCtrl) opts.signal = self._abortCtrl.signal;
                                global.fetch(self.url, opts).then(function(res) {
                                    if (self._closed) return;
                                    if (!res || !res.ok) throw new Error('EventSource HTTP ' + (res ? res.status : 'error'));
                                    self.readyState = 1;
                                    self.dispatchEvent({ type: 'open', target: self });
                                    if (res.body && typeof res.body.getReader === 'function') {
                                        var reader = res.body.getReader();
                                        var dec = (typeof global.TextDecoder === 'function') ? new global.TextDecoder('utf-8') : null;
                                        var buf = '';
                                        function pump() {
                                            return reader.read().then(function(chunk) {
                                                if (self._closed || !chunk || chunk.done) return;
                                                buf += dec ? dec.decode(chunk.value, { stream: true }) : String(chunk.value || '');
                                                var parts = buf.split(/\r?\n\r?\n/);
                                                buf = parts.pop() || '';
                                                parts.forEach(function(block) {
                                                    var dataLines = [];
                                                    var evType = 'message';
                                                    var lastId = '';
                                                    block.split(/\r?\n/).forEach(function(line) {
                                                        if (line.indexOf('data:') === 0) dataLines.push(line.slice(5).replace(/^ /, ''));
                                                        else if (line.indexOf('event:') === 0) evType = line.slice(6).trim() || 'message';
                                                        else if (line.indexOf('id:') === 0) lastId = line.slice(3).trim();
                                                    });
                                                    if (dataLines.length) {
                                                        self.dispatchEvent({ type: evType, data: dataLines.join('\n'), lastEventId: lastId, origin: self.url, target: self });
                                                    }
                                                });
                                                return pump();
                                            });
                                        }
                                        return pump();
                                    }
                                }).catch(function(err) {
                                    if (self._closed) return;
                                    self.readyState = 2;
                                    self.dispatchEvent({ type: 'error', error: err, target: self });
                                });
                            }
                        };
                        global.EventSource.CONNECTING = 0;
                        global.EventSource.OPEN = 1;
                        global.EventSource.CLOSED = 2;
                        global.EventSource.prototype.addEventListener = function(type, fn) {
                            if (typeof fn !== 'function') return;
                            var t = String(type);
                            if (!this._listeners[t]) this._listeners[t] = [];
                            if (this._listeners[t].indexOf(fn) === -1) this._listeners[t].push(fn);
                        };
                        global.EventSource.prototype.removeEventListener = function(type, fn) {
                            var list = this._listeners[String(type)];
                            if (!list) return;
                            var idx = list.indexOf(fn);
                            if (idx !== -1) list.splice(idx, 1);
                        };
                        global.EventSource.prototype.dispatchEvent = function(evt) {
                            if (!evt || !evt.type) return true;
                            var h = this['on' + evt.type];
                            if (typeof h === 'function') { try { h.call(this, evt); } catch (e) { console.error(e); } }
                            var list = this._listeners[evt.type];
                            if (list) list.slice().forEach(function(fn) { try { fn.call(this, evt); } catch (e) { console.error(e); } }, this);
                            return true;
                        };
                        global.EventSource.prototype.close = function() {
                            this._closed = true;
                            this.readyState = 2;
                            if (this._abortCtrl) { try { this._abortCtrl.abort(); } catch (_) {} }
                        };
                    }

                    if (typeof global.ImageData === 'undefined') {
                        global.ImageData = function ImageData(arg1, arg2, arg3) {
                            if (arg1 && typeof arg1.length === 'number') {
                                var w = Number(arg2);
                                var expectedPixels = arg1.length / 4;
                                var h = arg3 !== undefined ? Number(arg3) : Math.floor(expectedPixels / w);
                                if (!(w > 0) || !(h > 0) || arg1.length !== w * h * 4) {
                                    throw new Error('Invalid ImageData dimensions');
                                }
                                this.data = arg1 instanceof Uint8ClampedArray ? arg1 : new Uint8ClampedArray(arg1);
                                this.width = w;
                                this.height = h;
                            } else {
                                var width = Number(arg1);
                                var height = Number(arg2);
                                if (!(width > 0) || !(height > 0)) {
                                    throw new Error('Invalid ImageData dimensions');
                                }
                                this.width = width;
                                this.height = height;
                                this.data = new Uint8ClampedArray(width * height * 4);
                            }
                            this.colorSpace = 'srgb';
                        };
                    }

                    function __parseCssColorRgba(colorStr, alphaMul) {
                        var aMul = (alphaMul === undefined || alphaMul === null) ? 1 : Number(alphaMul);
                        if (isNaN(aMul)) aMul = 1;
                        aMul = Math.max(0, Math.min(1, aMul));
                        var s = String(colorStr || '#000000').trim().toLowerCase();
                        var r = 0, g = 0, b = 0, a = 255;
                        if (s === 'transparent') { return [0, 0, 0, 0]; }
                        if (s === 'white') { r = 255; g = 255; b = 255; }
                        else if (s === 'red') { r = 255; }
                        else if (s === 'green') { g = 128; }
                        else if (s === 'blue') { b = 255; }
                        else if (s.charAt(0) === '#') {
                            var hex = s.slice(1);
                            if (hex.length === 3 || hex.length === 4) {
                                r = parseInt(hex[0] + hex[0], 16) || 0;
                                g = parseInt(hex[1] + hex[1], 16) || 0;
                                b = parseInt(hex[2] + hex[2], 16) || 0;
                                if (hex.length === 4) a = parseInt(hex[3] + hex[3], 16) || 255;
                            } else if (hex.length === 6 || hex.length === 8) {
                                r = parseInt(hex.slice(0, 2), 16) || 0;
                                g = parseInt(hex.slice(2, 4), 16) || 0;
                                b = parseInt(hex.slice(4, 6), 16) || 0;
                                if (hex.length === 8) a = parseInt(hex.slice(6, 8), 16) || 255;
                            }
                        } else {
                            var m = /^rgba?\(\s*([0-9.]+)\s*,\s*([0-9.]+)\s*,\s*([0-9.]+)(?:\s*,\s*([0-9.]+))?\s*\)$/.exec(s);
                            if (m) {
                                r = Math.max(0, Math.min(255, Math.round(Number(m[1]))));
                                g = Math.max(0, Math.min(255, Math.round(Number(m[2]))));
                                b = Math.max(0, Math.min(255, Math.round(Number(m[3]))));
                                if (m[4] !== undefined) a = Math.max(0, Math.min(255, Math.round(Number(m[4]) * 255)));
                            }
                        }
                        return [r, g, b, Math.round(a * aMul)];
                    }

                    function __scaleCropRgba(srcRgba, srcW, srcH, sx, sy, sw, sh, dstW, dstH) {
                        var out = new Uint8ClampedArray(dstW * dstH * 4);
                        if (!(srcW > 0) || !(srcH > 0) || !(sw > 0) || !(sh > 0) || !(dstW > 0) || !(dstH > 0)) {
                            return out;
                        }
                        for (var dy = 0; dy < dstH; dy++) {
                            var py = Math.min(srcH - 1, Math.max(0, Math.floor(sy + (dy + 0.5) * sh / dstH)));
                            for (var dx = 0; dx < dstW; dx++) {
                                var px = Math.min(srcW - 1, Math.max(0, Math.floor(sx + (dx + 0.5) * sw / dstW)));
                                var sIdx = (py * srcW + px) * 4;
                                var dIdx = (dy * dstW + dx) * 4;
                                out[dIdx] = srcRgba[sIdx];
                                out[dIdx + 1] = srcRgba[sIdx + 1];
                                out[dIdx + 2] = srcRgba[sIdx + 2];
                                out[dIdx + 3] = srcRgba[sIdx + 3];
                            }
                        }
                        return out;
                    }

                    if (typeof global.ImageBitmap === 'undefined') {
                        global.ImageBitmap = function ImageBitmap(width, height, rgba) {
                            this._width = Math.max(0, width | 0);
                            this._height = Math.max(0, height | 0);
                            this._rgba = rgba ? (rgba instanceof Uint8ClampedArray ? rgba : new Uint8ClampedArray(rgba))
                                : new Uint8ClampedArray(this._width * this._height * 4);
                            this._closed = false;
                        };
                        Object.defineProperty(global.ImageBitmap.prototype, 'width', {
                            get: function() { return this._closed ? 0 : this._width; }
                        });
                        Object.defineProperty(global.ImageBitmap.prototype, 'height', {
                            get: function() { return this._closed ? 0 : this._height; }
                        });
                        global.ImageBitmap.prototype.close = function() {
                            this._closed = true;
                            this._rgba = new Uint8ClampedArray(0);
                        };
                    }

                    if (typeof global.createImageBitmap === 'undefined') {
                        global.createImageBitmap = function createImageBitmap(image) {
                            var args = Array.prototype.slice.call(arguments, 1);
                            var hasCrop = args.length >= 4 && typeof args[0] === 'number' && typeof args[1] === 'number' &&
                                typeof args[2] === 'number' && typeof args[3] === 'number';
                            var opts = (hasCrop ? args[4] : args[0]) || {};

                            function finishBitmap(srcW, srcH, srcRgba) {
                                var sx = hasCrop ? args[0] : 0;
                                var sy = hasCrop ? args[1] : 0;
                                var sw = hasCrop ? args[2] : srcW;
                                var sh = hasCrop ? args[3] : srcH;
                                var dstW = Number(opts.resizeWidth) > 0 ? Math.round(Number(opts.resizeWidth)) : Math.max(1, Math.round(Math.abs(sw)));
                                var dstH = Number(opts.resizeHeight) > 0 ? Math.round(Number(opts.resizeHeight)) : Math.max(1, Math.round(Math.abs(sh)));
                                var finalRgba = (sx === 0 && sy === 0 && sw === srcW && sh === srcH && dstW === srcW && dstH === srcH)
                                    ? new Uint8ClampedArray(srcRgba)
                                    : __scaleCropRgba(srcRgba, srcW, srcH, sx, sy, sw, sh, dstW, dstH);
                                return new global.ImageBitmap(dstW, dstH, finalRgba);
                            }

                            if (!image) {
                                return Promise.reject(new TypeError('createImageBitmap requires a valid image source'));
                            }
                            if (image instanceof global.ImageBitmap) {
                                if (image._closed) {
                                    return Promise.reject(new global.DOMException('ImageBitmap is closed.', 'InvalidStateError'));
                                }
                                return Promise.resolve(finishBitmap(image._width, image._height, image._rgba));
                            }
                            if (image instanceof global.ImageData || (image.data && typeof image.width === 'number' && typeof image.height === 'number')) {
                                return Promise.resolve(finishBitmap(image.width, image.height, __toUint8(image.data)));
                            }
                            if (image._rgba && typeof image.width === 'number' && typeof image.height === 'number') {
                                return Promise.resolve(finishBitmap(image.width, image.height, image._rgba));
                            }
                            var bytes = null;
                            if (image instanceof global.Blob) {
                                bytes = image._bytes;
                            } else if (image instanceof ArrayBuffer || ArrayBuffer.isView(image)) {
                                bytes = __toUint8(image);
                            }
                            if (bytes) {
                                var b64 = __uint8ToBase64(bytes);
                                return __callHost('runtime.decodeImageBitmap', [b64]).then(function(res) {
                                    var decoded = __base64ToUint8(res.rgbaBase64 || '');
                                    return finishBitmap(Number(res.width || 1), Number(res.height || 1), decoded);
                                });
                            }
                            return Promise.reject(new global.DOMException('Unsupported createImageBitmap source.', 'NotSupportedError'));
                        };
                    }

                    if (typeof global.OffscreenCanvas === 'undefined') {
                        global.OffscreenCanvas = function OffscreenCanvas(width, height) {
                            this._width = Math.max(0, Math.round(Number(width) || 0));
                            this._height = Math.max(0, Math.round(Number(height) || 0));
                            this._rgba = new Uint8ClampedArray(this._width * this._height * 4);
                            this._ctx2d = null;
                        };
                        Object.defineProperty(global.OffscreenCanvas.prototype, 'width', {
                            get: function() { return this._width; },
                            set: function(v) {
                                this._width = Math.max(0, Math.round(Number(v) || 0));
                                this._rgba = new Uint8ClampedArray(this._width * this._height * 4);
                            }
                        });
                        Object.defineProperty(global.OffscreenCanvas.prototype, 'height', {
                            get: function() { return this._height; },
                            set: function(v) {
                                this._height = Math.max(0, Math.round(Number(v) || 0));
                                this._rgba = new Uint8ClampedArray(this._width * this._height * 4);
                            }
                        });
                        global.OffscreenCanvas.prototype.getContext = function(type) {
                            if (type !== '2d') return null;
                            if (this._ctx2d) return this._ctx2d;
                            var canvas = this;
                            var stateStack = [];
                            var state = {
                                fillStyle: '#000000',
                                strokeStyle: '#000000',
                                lineWidth: 1,
                                globalAlpha: 1,
                                globalCompositeOperation: 'source-over',
                                font: '10px sans-serif',
                                textAlign: 'start',
                                textBaseline: 'alphabetic',
                                imageSmoothingEnabled: true,
                                tx: 0, ty: 0, sx: 1, sy: 1
                            };
                            var currentPath = null;
                            var ctx = {
                                canvas: canvas,
                                save: function() { stateStack.push(Object.assign({}, state)); },
                                restore: function() { if (stateStack.length > 0) state = stateStack.pop(); },
                                translate: function(x, y) { state.tx += Number(x) || 0; state.ty += Number(y) || 0; },
                                scale: function(x, y) { state.sx *= Number(x) || 1; state.sy *= Number(y) || 1; },
                                rotate: function() {},
                                setTransform: function(a, b, c, d, e, f) {
                                    state.sx = Number(a) || 1; state.sy = Number(d) || 1;
                                    state.tx = Number(e) || 0; state.ty = Number(f) || 0;
                                },
                                resetTransform: function() { state.tx = 0; state.ty = 0; state.sx = 1; state.sy = 1; },
                                clearRect: function(x, y, w, h) {
                                    var cw = canvas._width, ch = canvas._height;
                                    var x0 = Math.max(0, Math.floor(Number(x) + state.tx));
                                    var y0 = Math.max(0, Math.floor(Number(y) + state.ty));
                                    var x1 = Math.min(cw, Math.ceil(Number(x) + state.tx + Number(w)));
                                    var y1 = Math.min(ch, Math.ceil(Number(y) + state.ty + Number(h)));
                                    for (var py = y0; py < y1; py++) {
                                        for (var px = x0; px < x1; px++) {
                                            var idx = (py * cw + px) * 4;
                                            canvas._rgba[idx] = 0; canvas._rgba[idx + 1] = 0;
                                            canvas._rgba[idx + 2] = 0; canvas._rgba[idx + 3] = 0;
                                        }
                                    }
                                },
                                fillRect: function(x, y, w, h) {
                                    var col = __parseCssColorRgba(ctx.fillStyle, ctx.globalAlpha);
                                    var cw = canvas._width, ch = canvas._height;
                                    var x0 = Math.max(0, Math.floor(Number(x) * state.sx + state.tx));
                                    var y0 = Math.max(0, Math.floor(Number(y) * state.sy + state.ty));
                                    var x1 = Math.min(cw, Math.ceil((Number(x) + Number(w)) * state.sx + state.tx));
                                    var y1 = Math.min(ch, Math.ceil((Number(y) + Number(h)) * state.sy + state.ty));
                                    for (var py = y0; py < y1; py++) {
                                        for (var px = x0; px < x1; px++) {
                                            var idx = (py * cw + px) * 4;
                                            canvas._rgba[idx] = col[0]; canvas._rgba[idx + 1] = col[1];
                                            canvas._rgba[idx + 2] = col[2]; canvas._rgba[idx + 3] = col[3];
                                        }
                                    }
                                },
                                strokeRect: function() {},
                                beginPath: function() { currentPath = []; },
                                closePath: function() {},
                                moveTo: function(x, y) { if (currentPath) currentPath.push({ op: 'M', x: x, y: y }); },
                                lineTo: function(x, y) { if (currentPath) currentPath.push({ op: 'L', x: x, y: y }); },
                                rect: function(x, y, w, h) { currentPath = [{ op: 'R', x: x, y: y, w: w, h: h }]; },
                                arc: function(cx, cy, r) {
                                    currentPath = [{ op: 'R', x: cx - r, y: cy - r, w: r * 2, h: r * 2 }];
                                },
                                fill: function() {
                                    if (!currentPath || currentPath.length === 0) return;
                                    var p = currentPath[0];
                                    if (p.op === 'R') ctx.fillRect(p.x, p.y, p.w, p.h);
                                },
                                stroke: function() {},
                                clip: function() {},
                                fillText: function() {},
                                strokeText: function() {},
                                measureText: function(text) { return { width: String(text || '').length * 6 }; },
                                createImageData: function(w, h) { return new global.ImageData(w, h); },
                                getImageData: function(sx, sy, sw, sh) {
                                    var x = Math.round(Number(sx) || 0);
                                    var y = Math.round(Number(sy) || 0);
                                    var w = Math.max(1, Math.round(Number(sw) || 0));
                                    var h = Math.max(1, Math.round(Number(sh) || 0));
                                    var out = new Uint8ClampedArray(w * h * 4);
                                    var cw = canvas._width, ch = canvas._height;
                                    for (var py = 0; py < h; py++) {
                                        var syy = y + py;
                                        if (syy < 0 || syy >= ch) continue;
                                        for (var px = 0; px < w; px++) {
                                            var sxx = x + px;
                                            if (sxx < 0 || sxx >= cw) continue;
                                            var sIdx = (syy * cw + sxx) * 4;
                                            var dIdx = (py * w + px) * 4;
                                            out[dIdx] = canvas._rgba[sIdx];
                                            out[dIdx + 1] = canvas._rgba[sIdx + 1];
                                            out[dIdx + 2] = canvas._rgba[sIdx + 2];
                                            out[dIdx + 3] = canvas._rgba[sIdx + 3];
                                        }
                                    }
                                    return new global.ImageData(out, w, h);
                                },
                                putImageData: function(imgData, dx, dy) {
                                    if (!imgData || !imgData.data) return;
                                    var w = imgData.width | 0, h = imgData.height | 0;
                                    var x0 = Math.round(Number(dx) || 0), y0 = Math.round(Number(dy) || 0);
                                    var cw = canvas._width, ch = canvas._height;
                                    for (var py = 0; py < h; py++) {
                                        var dstY = y0 + py;
                                        if (dstY < 0 || dstY >= ch) continue;
                                        for (var px = 0; px < w; px++) {
                                            var dstX = x0 + px;
                                            if (dstX < 0 || dstX >= cw) continue;
                                            var sIdx = (py * w + px) * 4;
                                            var dIdx = (dstY * cw + dstX) * 4;
                                            canvas._rgba[dIdx] = imgData.data[sIdx];
                                            canvas._rgba[dIdx + 1] = imgData.data[sIdx + 1];
                                            canvas._rgba[dIdx + 2] = imgData.data[sIdx + 2];
                                            canvas._rgba[dIdx + 3] = imgData.data[sIdx + 3];
                                        }
                                    }
                                },
                                drawImage: function(img) {
                                    if (!img || !img._rgba) return;
                                    var srcW = img._width || img.width || 0;
                                    var srcH = img._height || img.height || 0;
                                    if (!(srcW > 0) || !(srcH > 0)) return;
                                    var sx = 0, sy = 0, sw = srcW, sh = srcH;
                                    var dx = 0, dy = 0, dw = srcW, dh = srcH;
                                    if (arguments.length === 3) {
                                        dx = Number(arguments[1]) || 0; dy = Number(arguments[2]) || 0;
                                    } else if (arguments.length === 5) {
                                        dx = Number(arguments[1]) || 0; dy = Number(arguments[2]) || 0;
                                        dw = Number(arguments[3]) || srcW; dh = Number(arguments[4]) || srcH;
                                    } else if (arguments.length >= 9) {
                                        sx = Number(arguments[1]) || 0; sy = Number(arguments[2]) || 0;
                                        sw = Number(arguments[3]) || srcW; sh = Number(arguments[4]) || srcH;
                                        dx = Number(arguments[5]) || 0; dy = Number(arguments[6]) || 0;
                                        dw = Number(arguments[7]) || sw; dh = Number(arguments[8]) || sh;
                                    }
                                    var tx = Math.round(dx * state.sx + state.tx);
                                    var ty = Math.round(dy * state.sy + state.ty);
                                    var tw = Math.max(1, Math.round(dw * state.sx));
                                    var th = Math.max(1, Math.round(dh * state.sy));
                                    var scaled = __scaleCropRgba(img._rgba, srcW, srcH, sx, sy, sw, sh, tw, th);
                                    var alphaMul = Math.max(0, Math.min(1, Number(ctx.globalAlpha)));
                                    var cw = canvas._width, ch = canvas._height;
                                    for (var py = 0; py < th; py++) {
                                        var dstY = ty + py;
                                        if (dstY < 0 || dstY >= ch) continue;
                                        for (var px = 0; px < tw; px++) {
                                            var dstX = tx + px;
                                            if (dstX < 0 || dstX >= cw) continue;
                                            var sIdx = (py * tw + px) * 4;
                                            var dIdx = (dstY * cw + dstX) * 4;
                                            var sa = (scaled[sIdx + 3] / 255) * alphaMul;
                                            if (sa <= 0) continue;
                                            var da = canvas._rgba[dIdx + 3] / 255;
                                            var outA = sa + da * (1 - sa);
                                            if (outA <= 0) continue;
                                            canvas._rgba[dIdx] = Math.round((scaled[sIdx] * sa + canvas._rgba[dIdx] * da * (1 - sa)) / outA);
                                            canvas._rgba[dIdx + 1] = Math.round((scaled[sIdx + 1] * sa + canvas._rgba[dIdx + 1] * da * (1 - sa)) / outA);
                                            canvas._rgba[dIdx + 2] = Math.round((scaled[sIdx + 2] * sa + canvas._rgba[dIdx + 2] * da * (1 - sa)) / outA);
                                            canvas._rgba[dIdx + 3] = Math.round(outA * 255);
                                        }
                                    }
                                }
                            };
                            ['fillStyle','strokeStyle','lineWidth','globalAlpha','globalCompositeOperation','font','textAlign','textBaseline','imageSmoothingEnabled'].forEach(function(prop) {
                                Object.defineProperty(ctx, prop, {
                                    get: function() { return state[prop]; },
                                    set: function(val) { state[prop] = val; }
                                });
                            });
                            this._ctx2d = ctx;
                            return ctx;
                        };
                        global.OffscreenCanvas.prototype.transferToImageBitmap = function() {
                            var copy = new Uint8ClampedArray(this._rgba);
                            return new global.ImageBitmap(this._width, this._height, copy);
                        };
                        global.OffscreenCanvas.prototype.convertToBlob = function(options) {
                            var type = (options && options.type) ? String(options.type) : 'image/png';
                            return Promise.resolve(new global.Blob([this._rgba], { type: type }));
                        };
                    }

                    // 9b. Forward-compatible namespace shim. Explicitly implemented APIs
                    // remain authoritative; unknown Chrome namespaces/methods are routed
                    // to the host instead of failing with 'undefined is not a function'.
                    // Events are registered lazily with the same host event registry used
                    // by the explicit namespace definitions above.
                    var __ignoredChromeProps = {
                        '__esModule': true, 'default': true, 'then': true, 'catch': true,
                        'finally': true, 'toJSON': true, 'valueOf': true, 'toString': true,
                        'constructor': true, 'prototype': true, '\u0024\u0024typeof': true, 'nodeType': true
                    };
                    var __nativeFunctionProps = {
                        'valueOf': true, 'toString': true, 'constructor': true, 'prototype': true
                    };
                    var __gatedChromeNamespaces = {
                        'declarativeNetRequest': true
                    };
                    function __dynamicNamespace(path) {
                        var callable = function() {
                            return __callHost(path, Array.prototype.slice.call(arguments));
                        };
                        if (typeof Proxy !== 'undefined') {
                            return new Proxy(callable, {
                                get: function(target, prop) {
                                    if (typeof prop !== 'string') return target[prop];
                                    if (__nativeFunctionProps[prop]) return target[prop];
                                    if (__ignoredChromeProps[prop]) return undefined;
                                    if (/^on[A-Z]/.test(prop)) return __createEvent(path + '.' + prop);
                                    return __dynamicNamespace(path + '.' + prop);
                                },
                                apply: function(target, thisArg, args) {
                                    return __callHost(path, args);
                                }
                            });
                        }
                        return callable;
                    }
                    if (__hasDnrPermission) {
                        global.chrome.declarativeNetRequest = __dnrApiObj;
                    }
                    if (typeof Proxy !== 'undefined') {
                        global.chrome = new Proxy(global.chrome, {
                            get: function(target, prop) {
                                if (prop in target || typeof prop !== 'string') return target[prop];
                                if (__gatedChromeNamespaces[prop]) return target[prop];
                                if (__ignoredChromeProps[prop]) return undefined;
                                if (/^on[A-Z]/.test(prop)) return __createEvent(prop);
                                return __dynamicNamespace(prop);
                            }
                        });
                        global.browser = global.chrome;
                    }

                    // 10. importScripts implementation
                    // This primitive is synchronous by design. The native callback evaluates each
                    // script in-order in the same isolate/context before returning to JavaScript.
                    global.importScripts = function() {
                        return __orionNativeImportScripts.apply(global, arguments);
                    };

                    // 11. Event Dispatcher
                    global.__orionDispatchEvent = function(eventName, payloadJson) {
                        var payload = null;
                        if (typeof payloadJson === 'string') {
                            if (payloadJson.length > 0) {
                                try { payload = JSON.parse(payloadJson); } catch (e) { payload = payloadJson; }
                            }
                        } else if (payloadJson !== undefined && payloadJson !== null) {
                            payload = payloadJson;
                        }

                        if (eventName === 'runtime.wsEvent') {
                            var wsId = payload && payload.id ? String(payload.id) : '';
                            var ws = wsId ? __wsRegistry[wsId] : null;
                            if (!ws) return false;
                            var evType = payload.type || '';
                            if (evType === 'open') {
                                ws.readyState = 1;
                                ws.protocol = payload.protocol || '';
                                var openEvt = { type: 'open', target: ws, currentTarget: ws };
                                if (typeof ws.onopen === 'function') { try { ws.onopen(openEvt); } catch (e) { console.error(e); } }
                                ws.dispatchEvent(openEvt);
                                return true;
                            }
                            if (evType === 'message') {
                                var msgData = payload.data;
                                if (payload.isBinary) {
                                    var rawBytes = __base64ToUint8(payload.dataBase64 || '');
                                    msgData = ws.binaryType === 'arraybuffer' ? rawBytes.buffer : new global.Blob([rawBytes]);
                                }
                                var msgEvt = { type: 'message', data: msgData, origin: ws.url, target: ws, currentTarget: ws };
                                if (typeof ws.onmessage === 'function') { try { ws.onmessage(msgEvt); } catch (e) { console.error(e); } }
                                ws.dispatchEvent(msgEvt);
                                return true;
                            }
                            if (evType === 'error') {
                                var errEvt = { type: 'error', message: payload.message || 'WebSocket error', target: ws, currentTarget: ws };
                                if (typeof ws.onerror === 'function') { try { ws.onerror(errEvt); } catch (e) { console.error(e); } }
                                ws.dispatchEvent(errEvt);
                                return true;
                            }
                            if (evType === 'close') {
                                ws.readyState = 3;
                                delete __wsRegistry[wsId];
                                var closeEvt = { type: 'close', code: payload.code || 1000, reason: payload.reason || '', wasClean: !!payload.wasClean, target: ws, currentTarget: ws };
                                if (typeof ws.onclose === 'function') { try { ws.onclose(closeEvt); } catch (e) { console.error(e); } }
                                ws.dispatchEvent(closeEvt);
                                return true;
                            }
                            return false;
                        }

                        if (eventName === 'runtime.onMessage' || eventName === 'onMessage' ||
                            eventName === 'runtime.onMessageExternal' || eventName === 'onMessageExternal' ||
                            eventName === 'runtime.onUserScriptMessage') {
                            var message = (payload && payload.message !== undefined) ? payload.message : payload;
                            var sender = (payload && payload.sender) ? payload.sender : { id: global.chrome.runtime.id };
                            var callbackId = (payload && payload.callbackId) ? payload.callbackId : (payload ? payload.messageId : null);
                            var keepaliveHandle = callbackId || ('msg_' + Date.now());
                            var responseSent = false;
                            var targetMsgEvent = (eventName === 'runtime.onMessageExternal' || eventName === 'onMessageExternal')
                                ? global.chrome.runtime.onMessageExternal
                                : ((eventName === 'runtime.onUserScriptMessage')
                                    ? global.chrome.runtime.onUserScriptMessage
                                    : global.chrome.runtime.onMessage);
                            var sendResponse = function(response) {
                                if (responseSent) return;
                                responseSent = true;
                                __callHost('runtime.sendResponse', [payload ? payload.messageId : null, callbackId, response]);
                                __callHost('runtime.keepalive', ['endMessageResponse', keepaliveHandle]);
                            };

                            var msgListeners = typeof targetMsgEvent._getListeners === 'function' ? targetMsgEvent._getListeners() : [];
                            if (msgListeners.length === 0) {
                                if (callbackId) {
                                    __callHost('runtime.noReceiver', [callbackId]);
                                }
                                return false;
                            }

                            var asyncExpected = false;
                            var pendingPromises = 0;
                            for (var mi = 0; mi < msgListeners.length; mi++) {
                                try {
                                    var mRes = msgListeners[mi](message, sender, sendResponse);
                                    if (mRes === true) {
                                        asyncExpected = true;
                                    } else if (mRes && typeof mRes.then === 'function') {
                                        asyncExpected = true;
                                        pendingPromises++;
                                        Promise.resolve(mRes).then(function(val) {
                                            pendingPromises--;
                                            if (!responseSent && (val !== undefined || pendingPromises === 0)) {
                                                sendResponse(val !== undefined ? val : null);
                                            }
                                        }, function(err) {
                                            pendingPromises--;
                                            console.error('Async runtime.onMessage listener rejected:', err);
                                            if (!responseSent && pendingPromises === 0) {
                                                sendResponse(null);
                                            }
                                        });
                                    }
                                } catch (mErr) {
                                    console.error('runtime.onMessage listener error:', mErr);
                                }
                            }
                            if (asyncExpected) {
                                __callHost('runtime.keepalive', ['startMessageResponse', keepaliveHandle, 'onMessageAsync']);
                            } else if (callbackId && !responseSent) {
                                sendResponse(null);
                            }
                            return asyncExpected;
                        }

                        if (eventName === 'runtime.onConnect' || eventName === 'onConnect' ||
                            eventName === 'runtime.onConnectExternal' || eventName === 'onConnectExternal' ||
                            eventName === 'runtime.onUserScriptConnect') {
                            var channelId = (payload && payload.channelId) ? payload.channelId : ('ch_' + Date.now());
                            var portName = (payload && payload.name) ? payload.name : '';
                            var sender = (payload && payload.sender) ? payload.sender : { id: global.chrome.runtime.id };
                            var port = new Port(channelId, portName, sender);
                            __activePorts[channelId] = port;
                            var targetConnectEvent = (eventName === 'runtime.onConnectExternal' || eventName === 'onConnectExternal')
                                ? global.chrome.runtime.onConnectExternal
                                : ((eventName === 'runtime.onUserScriptConnect')
                                    ? global.chrome.runtime.onUserScriptConnect
                                    : global.chrome.runtime.onConnect);
                            return targetConnectEvent._dispatch(port);
                        }

                        if (eventName === 'port.onMessage' || eventName === 'runtime.portMessage') {
                            var chId = payload ? payload.channelId : null;
                            var port = chId ? __activePorts[chId] : null;
                            if (port) {
                                var msg = (payload && payload.message !== undefined) ? payload.message : payload;
                                if (msg && typeof msg === 'object' && msg.__is_wrapped__ === true && 'value' in msg) {
                                    msg = msg.value;
                                }
                                return port.onMessage._dispatch(msg, port);
                            }
                            return false;
                        }

                        if (eventName === 'port.onDisconnect' || eventName === 'runtime.portDisconnect') {
                            var chId = payload ? payload.channelId : null;
                            var port = chId ? __activePorts[chId] : null;
                            if (port) {
                                delete __activePorts[chId];
                                return port.onDisconnect._dispatch(port);
                            }
                            return false;
                        }

                        if (eventName === 'install') {
                            var installEvt = new ExtendableEvent('install');
                            var installListeners = __workerListeners['install'] || [];
                            var installHandled = false;
                            for (var ii = 0; ii < installListeners.length; ii++) {
                                try { installListeners[ii](installEvt); installHandled = true; } catch (e) { console.error(e); }
                            }
                            return installHandled;
                        }

                        if (eventName === 'runtime.onInstalled' || eventName === 'onInstalled') {
                            var details = payload || { reason: 'install' };
                            if (typeof details === 'object' && !details.waitUntil) {
                                var extEvt = new ExtendableEvent('runtime.onInstalled');
                                details.waitUntil = extEvt.waitUntil;
                            }
                            return global.chrome.runtime.onInstalled._dispatch(details);
                        }

                        if (eventName === 'activate') {
                            var activateEvt = new ExtendableEvent('activate');
                            var activateListeners = __workerListeners['activate'] || [];
                            var activateHandled = false;
                            for (var ai = 0; ai < activateListeners.length; ai++) {
                                try { activateListeners[ai](activateEvt); activateHandled = true; } catch (e) { console.error(e); }
                            }
                            return activateHandled;
                        }

                        if (eventName === 'runtime.onStartup' || eventName === 'onStartup') {
                            return global.chrome.runtime.onStartup._dispatch();
                        }

                        if (eventName === 'runtime.onSuspend') {
                            return global.chrome.runtime.onSuspend._dispatch();
                        }

                        if (eventName === 'runtime.onSuspendCanceled') {
                            return global.chrome.runtime.onSuspendCanceled._dispatch();
                        }

                        if (eventName === 'storage.onChanged' || eventName === 'onChanged') {
                            var changes = payload ? (payload.changes || payload) : {};
                            var areaName = payload ? (payload.areaName || 'local') : 'local';
                            var areaHandled = false;
                            var areaObj = global.chrome && global.chrome.storage && global.chrome.storage[areaName];
                            if (areaObj && areaObj.onChanged) {
                                areaHandled = areaObj.onChanged._dispatch(changes) || areaHandled;
                            }
                            return global.chrome.storage.onChanged._dispatch(changes, areaName) || areaHandled;
                        }

                        if (eventName === 'alarms.onAlarm' || eventName === 'onAlarm') {
                            if (payload && typeof payload === 'object' && !payload.waitUntil) {
                                var extEvt = new ExtendableEvent('onAlarm');
                                payload.waitUntil = extEvt.waitUntil;
                            }
                            return global.chrome.alarms.onAlarm._dispatch(payload || {});
                        }

                        if (eventName === 'tabs.onUpdated') {
                            var updTabId = (payload && payload.tabId !== undefined) ? payload.tabId : 0;
                            var updChangeInfo = (payload && payload.changeInfo && typeof payload.changeInfo === 'object') ? payload.changeInfo : {};
                            var updTab = (payload && payload.tab && typeof payload.tab === 'object') ? payload.tab : {};
                            return global.chrome.tabs.onUpdated._dispatch(updTabId, updChangeInfo, updTab);
                        }

                        if (eventName === 'tabs.onCreated') {
                            var createdTab = (payload && payload.tab && typeof payload.tab === 'object') ? payload.tab : (payload || {});
                            return global.chrome.tabs.onCreated._dispatch(createdTab);
                        }

                        if (eventName === 'tabs.onRemoved') {
                            var remTabId = (payload && payload.tabId !== undefined) ? payload.tabId : 0;
                            var remInfo = (payload && payload.removeInfo && typeof payload.removeInfo === 'object') ? payload.removeInfo : {};
                            return global.chrome.tabs.onRemoved._dispatch(remTabId, remInfo);
                        }

                        if (eventName === 'tabs.onActivated') {
                            var actInfo = (payload && payload.activeInfo && typeof payload.activeInfo === 'object')
                                ? payload.activeInfo
                                : (payload && typeof payload === 'object' ? payload : {});
                            return global.chrome.tabs.onActivated._dispatch(actInfo);
                        }

                        if (eventName === 'action.onClicked') {
                            var clickedTab = (payload && payload.tab && typeof payload.tab === 'object') ? payload.tab : (payload || {});
                            return global.chrome.action.onClicked._dispatch(clickedTab);
                        }

                        // Generic Chrome event objects (history, downloads, bookmarks,
                        // permissions, webRequest, notifications, commands, etc.). Each
                        // dynamically created event is cached by its full API path, so the
                        // object received by addListener() is the same object dispatched here.
                        var dynamicEvent = __eventObjects[eventName];
                        if (dynamicEvent) {
                            var dynamicPayload = payload || {};
                            if (dynamicPayload && Array.isArray(dynamicPayload.args)) {
                                return dynamicEvent._dispatch.apply(null, dynamicPayload.args);
                            }
                            // Match the most common WebExtension event signatures while
                            // retaining a safe generic fallback for forward-compatible APIs.
                            if (eventName === 'history.onVisited') {
                                return dynamicEvent._dispatch(dynamicPayload.historyItem || dynamicPayload);
                            }
                            if (eventName === 'history.onVisitRemoved') {
                                return dynamicEvent._dispatch(dynamicPayload.removed || dynamicPayload);
                            }
                            if (eventName === 'downloads.onCreated' || eventName === 'downloads.onChanged' || eventName === 'downloads.onErased') {
                                return dynamicEvent._dispatch(dynamicPayload.downloadItem || dynamicPayload.downloadDelta || dynamicPayload.downloadId || dynamicPayload);
                            }
                            if (eventName.indexOf('bookmarks.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.bookmark || dynamicPayload);
                            }
                            if (eventName.indexOf('permissions.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.permissions || dynamicPayload);
                            }
                            if (eventName === 'webRequest.onAuthRequired') {
                                var authReqId = dynamicPayload.authRequestId || (dynamicPayload.details && dynamicPayload.details.requestId) || '';
                                var authDetails = dynamicPayload.details || dynamicPayload;
                                var authListeners = typeof dynamicEvent._getListeners === 'function' ? dynamicEvent._getListeners() : [];
                                var authResolved = false;
                                var submitAuthResolution = function(resp) {
                                    if (authResolved || !authReqId) return;
                                    if (!resp || typeof resp !== 'object') return;
                                    if (!resp.authCredentials && resp.cancel !== true) return;
                                    authResolved = true;
                                    try {
                                        __callHost('webRequest.resolveAuthRequired', [{ authRequestId: authReqId, response: resp }]);
                                    } catch (e) { console.error(e); }
                                };
                                for (var ai = 0; ai < authListeners.length; ai++) {
                                    try {
                                        var r = authListeners[ai](authDetails, function(asyncResp) {
                                            submitAuthResolution(asyncResp);
                                        });
                                        if (r && typeof r.then === 'function') {
                                            Promise.resolve(r).then(function(pr) { submitAuthResolution(pr); }).catch(function() {});
                                        } else if (r && typeof r === 'object') {
                                            submitAuthResolution(r);
                                        }
                                    } catch (e) { console.error(e); }
                                }
                                return authListeners.length > 0;
                            }
                            if (eventName.indexOf('webRequest.') === 0 || eventName.indexOf('webNavigation.') === 0) {
                                return dynamicEvent._dispatch(dynamicPayload.details || dynamicPayload);
                            }
                            if (eventName === 'sockets.tcp.onReceive' || eventName === 'sockets.udp.onReceive') {
                                var recvObj = Object.assign({}, dynamicPayload);
                                if (typeof recvObj.dataBase64 === 'string' && !recvObj.data) {
                                    var decoded = __base64ToUint8(recvObj.dataBase64);
                                    recvObj.data = decoded.buffer;
                                    delete recvObj.dataBase64;
                                }
                                return dynamicEvent._dispatch(recvObj);
                            }
                            if (eventName === 'commands.onCommand') {
                                return dynamicEvent._dispatch(dynamicPayload.command || dynamicPayload.name || dynamicPayload);
                            }
                            return dynamicEvent._dispatch(dynamicPayload);
                        }

                        // Generic DOM / worker event listeners fallback
                        if (__workerListeners[eventName] && __workerListeners[eventName].length > 0) {
                            var evt = new ExtendableEvent(eventName);
                            var listeners = __workerListeners[eventName];
                            for (var i = 0; i < listeners.length; i++) {
                                try { listeners[i](evt); } catch (e) { console.error(e); }
                            }
                            return true;
                        }

                        return false;
                    };
                })(this);
            """.trimIndent()
        }
}
