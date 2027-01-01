package com.swift.browser.videoengine.youtube

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.regex.Pattern

/**
 * URL, section, embed-eligibility, and pivot navigation helpers matching Youto's
 * `YouTubeLinks`, `YouTubeSection`, and `YouTubePivotNavigation`.
 */
object YouTubeLinks {
    const val HOME_URL = "https://m.youtube.com/"
    private val SHORTS_PATTERN = Pattern.compile("/shorts(?:/([A-Za-z0-9_-]{11}))?/?")
    private val VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$")
    private val PLAYLIST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{2,128}$")

    fun isYouTubePage(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = URI(url)
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            "https".equals(uri.scheme, ignoreCase = true) &&
                (host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtu.be")
        } catch (_: Exception) {
            false
        }
    }

    fun isShorts(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val uri = URI(url)
            val path = uri.rawPath ?: return false
            isYouTubePage(url) && SHORTS_PATTERN.matcher(path).matches()
        } catch (_: Exception) {
            false
        }
    }

    fun isBrowsePage(url: String?): Boolean {
        if (!isYouTubePage(url) || videoId(url) != null || isShorts(url)) return false
        return try {
            val path = URI(url).rawPath.orEmpty()
            path != "/watch" && path != "/redirect"
        } catch (_: Exception) {
            false
        }
    }

    /** Matches Youto's `YouTubeLinks.useEmbedded(url, inShorts)`: true for watchable non-Shorts videos. */
    fun useEmbedded(url: String?, inShorts: Boolean = false): Boolean =
        !inShorts && !isShorts(url) && videoId(url) != null

    fun videoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (VIDEO_ID_PATTERN.matcher(url).matches()) return url
        return try {
            val uri = URI(url)
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (host == "youtu.be") {
                val id = uri.rawPath?.trimStart('/')?.split('/')?.firstOrNull()
                return id?.takeIf { VIDEO_ID_PATTERN.matcher(it).matches() }
            }
            if (host != "youtube.com" && !host.endsWith(".youtube.com")) return null
            val path = uri.rawPath.orEmpty()
            val segment = when {
                path.startsWith("/shorts/") -> path.removePrefix("/shorts/").split('/').firstOrNull()
                path.startsWith("/embed/") -> path.removePrefix("/embed/").split('/').firstOrNull()
                path.startsWith("/live/") -> path.removePrefix("/live/").split('/').firstOrNull()
                path.startsWith("/v/") -> path.removePrefix("/v/").split('/').firstOrNull()
                else -> null
            }
            if (!segment.isNullOrBlank() && VIDEO_ID_PATTERN.matcher(segment).matches()) {
                return segment
            }
            queryParameter(url, "v")?.takeIf { VIDEO_ID_PATTERN.matcher(it).matches() }
        } catch (_: Exception) {
            null
        }
    }

    fun playlistId(url: String?): String {
        if (!isYouTubePage(url)) return ""
        val list = queryParameter(url, "list") ?: return ""
        if (!PLAYLIST_ID_PATTERN.matcher(list).matches()) return ""
        if (list.startsWith("RD", ignoreCase = true)) return ""
        return list
    }

    fun samePlaylist(firstUrl: String?, secondUrl: String?): Boolean {
        val list = playlistId(firstUrl)
        return list.isNotEmpty() && list == playlistId(secondUrl)
    }

    fun queryParameter(url: String?, key: String): String? {
        if (url.isNullOrBlank()) return null
        return try {
            val rawQuery = URI(url).rawQuery ?: return null
            for (pair in rawQuery.split('&')) {
                val parts = pair.split('=', limit = 2)
                if (parts.isNotEmpty() && URLDecoder.decode(parts[0], "UTF-8") == key) {
                    return if (parts.size == 2) URLDecoder.decode(parts[1], "UTF-8") else ""
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun watchAddress(urlOrId: String?): String {
        if (urlOrId.isNullOrBlank()) return ""
        val id = videoId(urlOrId) ?: return ""
        var out = "https://m.youtube.com/watch?v=$id"
        val list = queryParameter(urlOrId, "list")
        val index = queryParameter(urlOrId, "index")
        val isRadioMix = !urlOrId.startsWith("https://youtu.be/") &&
            !list.isNullOrBlank() &&
            list.startsWith("RD", ignoreCase = true)
        if (!list.isNullOrBlank() && !isRadioMix) {
            out += "&list=${URLEncoder.encode(list, "UTF-8")}"
            if (!index.isNullOrBlank()) {
                out += "&index=${URLEncoder.encode(index, "UTF-8")}"
            }
        }
        return out
    }

    fun sectionOf(url: String?): String {
        if (url.isNullOrBlank() || !isYouTubePage(url)) return ""
        return try {
            val uri = URI(url)
            val path = uri.rawPath.orEmpty()
            if (SHORTS_PATTERN.matcher(path).matches()) return "shorts"
            if (uri.rawQuery != null && videoId(url) != null) return ""
            when (path) {
                "", "/" -> "home"
                "/feed/subscriptions", "/feed/subscriptions/" -> "subscriptions"
                "/feed/library", "/feed/library/", "/feed/you", "/feed/you/" -> "you"
                else -> ""
            }
        } catch (_: Exception) {
            ""
        }
    }

    fun pivotScript(section: String): String {
        val wantedIndex = when (section) {
            "home" -> 0
            "shorts" -> 1
            "subscriptions" -> 2
            "you" -> 3
            else -> return "false"
        }
        return """
            (function(wanted){
              if(!/^https:\/\/(?:m\.|www\.)?youtube\.com$/.test(location.origin)) return false;
              const labels=['home','shorts','subscriptions','you'];
              const paths=['/','/shorts','/feed/subscriptions','/feed/you'];
              function route(url){
                if(url.origin!==location.origin||url.username||url.password||url.searchParams.has('v')) return -1;
                const path=url.pathname.replace(/\/+$/,'')||'/';
                return path==='/feed/library'?3:paths.indexOf(path);
              }
              if(route(new URL(location.href))===wanted) return true;
              function usable(node){
                return node.isConnected && typeof node.click==='function' &&
                  !node.closest('[disabled],[aria-disabled=true],[inert],[download],[target=_blank]');
              }
              function matches(link){
                const href=link.getAttribute('href');
                if(!href||!usable(link)) return false;
                try{ return route(new URL(link.href||href,location.href))===wanted; }catch(_){ return false; }
              }
              const bars='ytm-pivot-bar-renderer,ytm-mobile-bottom-bar-renderer,yt-pivot-bar-renderer,.pivot-bar-renderer,ytm-pivot-bar-view-model,yt-pivot-bar-view-model';
              const items='ytm-pivot-bar-item-renderer,ytm-pivot-bar-item-view-model,yt-pivot-bar-item-view-model';
              const roots=[document];
              let button=null, byIndex=null;
              for(const root of roots){
                for(const bar of root.querySelectorAll(bars)){
                  const scope=bar.shadowRoot||bar;
                  for(const link of scope.querySelectorAll('a[href]')) if(matches(link)){ link.click(); return true; }
                  let tabs=scope.querySelectorAll(items);
                  if(!tabs.length) tabs=scope.querySelectorAll('.pivot-bar-item-tab,[role=tab]');
                  tabs.forEach((tab,i)=>{
                    if(!usable(tab)) return;
                    const inner=tab.shadowRoot||tab;
                    const link=tab.hasAttribute('href')?tab:inner.querySelector('a[href],button[href],[role=tab][href]');
                    if(link){ if(matches(link)) button=link; return; }
                    const target=inner.querySelector('button,[role=tab],[role=button],.pivot-bar-item-tab')||tab;
                    if(!usable(target)) return;
                    const label=(target.getAttribute('aria-label')||tab.getAttribute('aria-label')||tab.textContent||'').split(',')[0].trim().toLowerCase();
                    if(label===labels[wanted]) button=button||target;
                    else if(i===wanted && tabs.length===4 && !labels.includes(label)) byIndex=byIndex||target;
                  });
                }
                if(button||byIndex) break;
                for(const host of root.querySelectorAll('ytm-app,ytm-app-shell,ytm-mobile-bottom-bar-renderer-container,.pivot-bar-container'))
                  if(host.shadowRoot) roots.push(host.shadowRoot);
              }
              if(button||byIndex){ (button||byIndex).click(); return true; }
              const selector=wanted===0
                ? 'a[href="/"],a[href^="/?"],a[href="'+location.origin+'/"]'
                : 'a[href*="'+paths[wanted]+'"]'+(wanted===3?',a[href*="/feed/library"]':'');
              for(const root of roots) for(const link of root.querySelectorAll(selector)) if(matches(link)){ link.click(); return true; }
              location.href = location.origin + paths[wanted];
              return true;
            })($wantedIndex)
        """.trimIndent()
    }
}
