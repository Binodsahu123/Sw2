// This runs in the embedded player, never on the watch page.
(function () {
  if (window === window.parent || location.origin !== 'https://www.youtube.com' ||
      !location.pathname.startsWith('/embed/')) return;

  // Mobile embeds can mount the top/bottom cards beside #movie_player.
  // The frame itself is the scope. Keep the video, poster, centre play button,
  // captions, transport, settings and all watch-page metadata intact.
  const selectors = [
    '.ytp-title', '.ytp-title-text', '.ytp-embed-title', '.ytp-gradient-top',
    '.ytp-title-link', '.ytp-title-channel', '.ytp-title-channel-logo',
    '.ytp-title-channel-name', '.ytp-embed-info-panel', '.ytp-embed-info',
    '.ytp-embed-header', '.ytp-embed-title-bar', '.ytp-embed-channel-logo',
    '.ytp-embed-video-info', '.ytp-embed-channel-avatar', '.ytp-title-channel-icon',
    '.ytp-embed-title-text', '.ytp-chrome-top .ytp-title-text-wrapper',
    'a[href*="/watch?v="]', 'a[href^="https://youtu.be/"]',
    'img[src*="yt3.ggpht.com/"]', 'img[src*="yt3.googleusercontent.com/"]',
    '.ytp-embed-video-title', '.ytp-embed-channel', '.ytp-embed-title-container',
    '.ytp-share-button', '.ytp-share-button-visible', '.ytp-embed-share-button',
    '.ytp-youtube-button', '.ytp-embed-youtube-button', '.ytp-impression-link',
    '.ytp-youtube-logo', '.ytp-embed-logo', '.ytp-embed-more-videos',
    '.ytp-embed-pause-overlay', '.ytp-embed-suggestions', '.ytp-pause-overlay-button',
    '.ytp-pause-overlay-container', '.ytp-pause-overlay', '.ytp-pause-overlay-controls',
    '.ytp-expand-pause-overlay', '.ytp-more-videos-view', '.ytp-more-videos',
    '.ytp-suggestion-set', '.ytp-suggestion-link', '.ytp-endscreen-content',
    '.ytp-videowall-still', '.ytp-ce-video', '.ytp-ce-playlist',
    '.ytp-autonav-endscreen-upnext-container',
    'ytm-embed-title-renderer', 'ytm-embed-video-details-renderer',
    'ytm-embed-more-videos-renderer', 'ytm-embed-share-button-renderer',
    'ytm-embed-youtube-button-renderer', '.ytp-watch-later-button',
    'button[aria-label="Share" i]', 'button[aria-label="More videos" i]',
    'a[aria-label="Watch on YouTube" i]', 'a[aria-label="YouTube" i]',
    'a[href*="/channel/"]', 'a[href^="https://www.youtube.com/@"]'
  ];
  const css = selectors.join(',\n') + ' { display: none !important; }';

  // During real playback the native tap layer owns the centre control.
  // Opacity preserves hit testing and leaves the timeline and spinner alone.
  const playingFlag='data-youto-running';
  const playingCss=':root[data-youto-running] .player-control-play-pause-icon,'+
    ':root[data-youto-running] .ytp-bezel:not(.ytp-bezel-text-wrapper) .ytp-bezel-icon svg[data-icon="pause"]'+
    ' { opacity: 0 !important; }';
  if (document.addEventListener) {
    let current=null, timer=null;
    function reset() {
      if(timer!==null)clearTimeout(timer);
      timer=null;
      current=null;
      document.documentElement?.removeAttribute(playingFlag);
    }
    document.addEventListener('playing',e=>{
      const v=e.target;
      if(v.tagName!=='VIDEO'||v.paused||v.ended||v===current)return;
      const player=document.getElementById('movie_player');
      if(player&&!player.contains(v))return;
      reset();
      current=v;
      timer=setTimeout(()=>{
        timer=null;
        if(current!==v)return;
        if(!v.isConnected||v.paused||v.ended||v.seeking||v.readyState<2){reset();return;}
        document.documentElement?.setAttribute(playingFlag,'');
        syncCenter();
      },500);
    },true);
    for(const name of ['pause','ended','emptied','waiting','seeking','error','loadstart'])
      document.addEventListener(name,e=>{if(e.target===current)reset();},true);
    if(window.addEventListener)window.addEventListener('pagehide',reset);
  }

  // Layouts with generated class names can put the channel and title in
  // plain text nodes. Match the current video locally, including a truncated
  // label. Never hide a rectangle over the picture or change its bounds.
  function topLabels(hide) {
    if (!document.createTreeWalker || !document.body) return 0;
    const player = document.getElementById('movie_player');
    let data = {};
    try { data = player?.getVideoData?.() || {}; } catch (_) {}
    const norm = s => (s || '').replace(/[\s\u200b-\u200f\u202a-\u202e]+/g,' ').trim().toLowerCase();
    const titles = [data.title, (document.title || '').replace(/ - YouTube$/i,'')].map(norm).filter(Boolean);
    const author = norm(data.author);
    const protectedNodes = 'video,canvas,.ytp-large-play-button,.ytp-chrome-bottom,.ytp-settings-menu,.ytp-error,.ytp-caption-window-container,[role=slider]';
    function top(el) {
      if (!el || el === player || el === document.body || el.closest(protectedNodes) ||
          el.querySelector(protectedNodes)) return false;
      const r = el.getBoundingClientRect();
      return r.top >= -2 && r.top < innerHeight * .3 && r.bottom <= innerHeight * .45 &&
        r.width > 2 && r.height > 2 && r.right > 0 && r.left < innerWidth;
    }
    let count = 0;
    function mark(el) {
      count++;
      if (hide) el.style.setProperty('display','none','important');
    }
    const text = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    for (let n; (n = text.nextNode());) {
      let el = n.parentElement;
      if (!el || /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE)$/.test(el.tagName)) continue;
      const label = norm(n.nodeValue).replace(/(?:\.{3}|…)$/,'').trim();
      if (!label || !(label === author || titles.some(t => label === t ||
            (label.length >= 6 && t.startsWith(label)) || (t.length >= 6 && label.startsWith(t))))) continue;
      if (!top(el)) continue;
      // A compact, text-only parent may also hold the avatar and channel name.
      while (top(el.parentElement) && !el.parentElement.querySelector('button,[role=button],input'))
        el = el.parentElement;
      mark(el);
    }
    for (const img of document.querySelectorAll('img')) {
      const r = img.getBoundingClientRect();
      if (r.left < innerWidth * .22 && r.width >= 12 && r.width <= innerWidth * .18 &&
          Math.abs(r.width-r.height) < 3 && top(img)) mark(img);
    }
    return count;
  }
  // The mobile embed may paint its own play glyph even with controls disabled.
  // Tell the native button whether it should draw. The tap action stays native.
  function centerVisible() {
    const selector='.player-control-play-pause-icon,.ytp-large-play-button,.ytp-spinner,.player-loading-spinner';
    for (const el of document.querySelectorAll(selector)) {
      const r = el.getBoundingClientRect();
      if (r.width < 8 || r.height < 8 || r.left > innerWidth*.55 || r.right < innerWidth*.45 ||
          r.top > innerHeight*.55 || r.bottom < innerHeight*.45) continue;
      if (el.matches?.(".player-control-play-pause-icon") && document.documentElement?.hasAttribute(playingFlag)) continue;
      if (el.checkVisibility && !el.checkVisibility({checkOpacity:true,checkVisibilityCSS:true})) continue;
      return true;
    }
    return false;
  }
  let lastCenter;
  function syncCenter() {
    if (!window.YoutoFrameSettings) return;
    const root = document.getElementById('movie_player');
    const id = root?.getVideoData?.()?.video_id;
    if (!id || !/^[a-zA-Z0-9_-]{11}$/.test(id)) return;
    const visible = centerVisible();
    if (lastCenter === id+visible) return;
    lastCenter = id+visible;
    window.YoutoFrameSettings.postMessage(JSON.stringify({type:'qa-center',video:id,visible}));
  }
  if (document.createTreeWalker) {
    let scheduled = false;
    const refresh = () => {
      if (scheduled) return;
      scheduled = true;
      requestAnimationFrame(() => { scheduled = false; topLabels(true); syncCenter(); });
    };
    for (const name of ['DOMContentLoaded','loadedmetadata','playing','pause','ended','emptied','waiting','canplay','transitionend'])
      document.addEventListener(name, refresh, true);
    // Only changes to the label or player UI require a pass. Ignore time
    // counters, the progress bar, style updates and ongoing caption changes.
    new MutationObserver(records => {
      if (scheduled) return;
      for (const m of records) {
        if (m.target.parentElement?.closest('.ytp-caption-window-container,.ytp-time-display')) continue;
        if (m.type === 'characterData' ? m.target.length > 5 :
            Array.from(m.addedNodes).some(n => n.nodeType === 1 || n.length > 5)) {refresh();break;}
      }
    }).observe(document,{childList:true,subtree:true,characterData:true});
    refresh();
  }

  // Invoked solely by the QA phone test. Return player UI classes and counts,
  // never links, video titles, channel names or text from the page.
  window.__youtoInspectEmbed = function () {
    const shown = e => {
      if (!e) return false;
      const r = e.getBoundingClientRect();
      return r.width > 1 && r.height > 1 && r.right > 0 && r.bottom > 0 &&
        r.top < innerHeight && r.left < innerWidth &&
        (!e.checkVisibility || e.checkVisibility({checkOpacity:true, checkVisibilityCSS:true}));
    };
    const targeted = Array.from(document.querySelectorAll(selectors.join(',')));
    const labels = topLabels(false);
    const visible = targeted.filter(shown).length + labels;
    const videoVisible = Array.from(document.querySelectorAll('video')).some(shown);
    const classes = new Set();
    for (const node of document.querySelectorAll('a,button,[role=button],[class*=title],[class*=share],[class*=logo],[class*=more],[class*=overlay]')) {
      if (!shown(node)) continue;
      for (const name of node.classList) if (/^(?:ytp-|ytm-|yt-|player-|embed-)[a-z-]{2,60}$/.test(name)) classes.add(name);
    }
    const summary = 'video='+videoVisible+' topLabels='+labels+' overlay='+visible+'/'+targeted.length+
      ' remaining='+Array.from(classes).slice(0,30).join(',');
    return {visible, videoVisible, summary, centerVisible:centerVisible()};
  };

  // One rule at document start also matches cards added later on pause,
  // seek and track changes. No timers or layout reads on the playback path.
  try {
    const sheet = new CSSStyleSheet();
    sheet.replaceSync(css+"\n"+playingCss);
    document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
    return;
  } catch (_) {
    // Older WebViews need a style element once the document root exists.
  }
  function install() {
    const style = document.createElement('style');
    style.textContent = css+"\n"+playingCss;
    (document.head || document.documentElement).appendChild(style);
  }
  if (document.documentElement) install();
  else {
    const observer = new MutationObserver(function () {
      if (!document.documentElement) return;
      observer.disconnect();
      install();
    });
    observer.observe(document, {childList: true});
  }
})();
