// One synchronous check on the foreground Shorts page. No background observer or media commands.
(() => {
  const path = location.pathname;
  if (window !== window.top || document.hidden || window.__youtoPlaybackBlocked ||
      !['https://m.youtube.com', 'https://www.youtube.com', 'https://youtube.com'].includes(location.origin) ||
      !/^\/shorts(?:\/[\w-]{11})?\/?$/.test(path)) return false;

  const carousel = 'shorts-carousel,.shorts-carousel,.ytShortsCarouselHost';
  const slot = '.ytShortsCarouselPlayerSlot,shorts-video,.shorts-video,.shorts-moveable-container';
  const decks = carousel + ',' + 'ytm-shorts,ytd-shorts,ytm-reel-watch-sequence-renderer,ytd-reel-watch-sequence-renderer,' +
                'ytm-shorts-surface-renderer,.reel-watch-sequence';
  const paid = 'ytm-reel-ad-renderer,ytd-reel-ad-renderer,ytm-shorts-ad-renderer,ytd-shorts-ad-renderer,' +
               'ytm-shorts-ad-view-model,yt-shorts-ad-view-model,ytm-reel-ad-view-model,yt-reel-ad-view-model';
  const slots = 'ytm-ad-slot-renderer,ytd-ad-slot-renderer,ytm-promoted-video-renderer,ytd-promoted-video-renderer';
  const flags = '[is-ad=""],[is-ad=true],[data-is-ad=true],[data-content-type=ad],[data-is-sponsored=true],[is-sponsored=true]';
  const players = '.html5-video-player.ad-showing,.html5-video-player.ad-interrupting';
  const cards = slot + ',' + 'ytm-reel-video-renderer,ytd-reel-video-renderer,ytm-shorts-video-renderer,ytd-shorts-video-renderer,' +
                'ytm-reel-item-renderer,ytm-shorts-item-renderer,ytm-shorts-lockup-view-model[is-active],' +
                'yt-shorts-video-view-model,ytm-shorts-video-view-model,.reel-video-in-sequence,' + paid;
  const frames = cards + ',' + slots + ',' + flags + ',' + players;
  const dialogs = 'dialog,[role=dialog],[aria-modal=true],ytm-bottom-sheet-renderer';
  const ignored = '[aria-hidden=true],ytm-comment-thread-renderer,ytd-comment-thread-renderer,' +
                  'ytm-paid-content-overlay-renderer,ytd-paid-content-overlay-renderer';
  const visible = e => {
    if (e.closest(ignored)) return false;
    if (e.checkVisibility) return e.checkVisibility({checkOpacity:true, checkVisibilityCSS:true});
    for (let p=e; p; p=p.parentElement) {
      const s=getComputedStyle(p);
      if (s.display==='none' || s.visibility!=='visible' || +s.opacity===0) return false;
    }
    return true;
  };
  const shown = e => {
    const r=e.getBoundingClientRect();
    return r.width>0 && r.height>0 && r.bottom>0 && r.top<innerHeight &&
           r.left<innerWidth && r.right>0 && visible(e);
  };
  const centered = e => {
    const r=e.getBoundingClientRect();
    return r.width>=120 && r.height>=160 && r.left<innerWidth/2 && r.right>innerWidth/2 &&
           r.top<innerHeight/2 && r.bottom>innerHeight/2 && !e.closest(dialogs) && visible(e);
  };
  if ([...document.querySelectorAll(dialogs)].some(shown)) return false;

  // Use the outer reel so an ad flag on its wrapper and a badge on its inner player both count.
  // A plain ad slot qualifies on its own only when it occupies the Shorts deck.
  const candidates = [...document.querySelectorAll(frames)];
  const carouselVideo = [...document.querySelectorAll('video')].find(v=>v.closest(carousel) && centered(v));
  const currentSlot = carouselVideo && (carouselVideo.closest('.ytShortsCarouselPlayerSlot') || carouselVideo.closest(slot));
  let item = currentSlot || candidates.find(e => centered(e) && (e.matches(cards) ||
      (e.closest(decks) && e.getBoundingClientRect().height >= innerHeight*.55)));
  // Some mobile layouts wrap the video in plain divs. Stay within a single viewport-sized
  // ancestor of the centered video, never search the entire deck for badges.
  if (!item) {
    const clip = [...document.querySelectorAll('video')].find(e => centered(e) && e.closest(decks));
    if (!clip) return false;
    for (let p=clip.parentElement; p && !p.matches(decks); p=p.parentElement) {
      if (centered(p) && p.getBoundingClientRect().height<=innerHeight*1.25) item=p;
    }
  }
  if (!item) return false;
  const deck = item.closest(decks);
  const belongs = e => {
    const owner = e.closest(cards);
    return !e.closest(dialogs) && (item===currentSlot || !owner || owner===item || centered(owner)) && shown(e);
  };
  const adMetadata = 'reels-ad-metadata-view-model,.ytwReelsAdMetadataViewModelHost,yt-ad-metadata-shape,.ytAdMetadataShapeHost';
  const adBadge = 'ad-badge-view-model,.ytwAdBadgeViewModelHost,.ytBadgeShapeAd';
  const badges = adMetadata + ',' + adBadge + ',' + 'ytm-ad-badge-renderer,ytd-ad-badge-renderer,yt-ad-badge-view-model,ytm-ad-badge-view-model,' +
                 'ytm-ad-player-overlay-renderer,ytd-ad-player-overlay-renderer,ytm-reel-ad-overlay-renderer,' +
                 'ytd-reel-ad-overlay-renderer,ytm-shorts-ad-overlay-renderer,ytd-shorts-ad-overlay-renderer,' +
                 'ytm-promoted-sparkles-web-renderer,ytd-promoted-sparkles-web-renderer,.ytAdBadgeViewModelHost,' +
                 '.ad-badge,.ytp-ad-player-overlay,.ytp-ad-simple-ad-badge,.video-ads.ytp-ad-module .ytp-ad-text';
  const labels = 'ytm-metadata-badge-renderer,ytd-metadata-badge-renderer,yt-badge-shape,' +
                 '.badge-shape-wiz__text,.metadata-badge,.ytBadgeShapeHost';
  const isLabel = s => /^(?:sponsored|advertisement|ad|إعلان|مموّل|ممول|प्रायोजित|विज्ञापन)$/i.test((s||'').trim());
  const skipButtons = 'button.ytp-ad-skip-button,button.ytp-ad-skip-button-modern,' +
                      'button.ytp-skip-ad-button,ytm-skip-ad-button-renderer button';
  const enabled = b => !b.disabled && !b.form && b.getAttribute('aria-disabled')!=='true' &&
                       !b.closest('a,[href],form,[role=link]') && belongs(b);
  const skip = [...item.querySelectorAll(skipButtons)].find(enabled);
  const explicit = paid + ',' + slots + ',' + flags + ',' + players;
  // Never parse a caption, creator endorsement or shopping link as a paid placement.
  const ad = skip || item.matches(explicit) ||
      [...item.querySelectorAll(explicit)].some(e => centered(e) && belongs(e)) ||
      [...item.querySelectorAll(badges)].some(belongs) ||
      [...item.querySelectorAll(labels)].some(e => belongs(e) &&
          (isLabel(e.getAttribute('aria-label')) || isLabel(e.textContent)));

  const last = window.__youtoLastShortAd;
  const now = Date.now();
  const video = [...item.querySelectorAll('video')].find(centered);
  const src = video && video.currentSrc;
  const same = last && last.item===item && last.path===path && !(src && last.src && src!==last.src);
  const modern = item===currentSlot;
  if (!ad) {
    // A click is only an attempt. Wait for the next non-ad reel, never count a vanished badge.
    if (last && !same && video && now-last.at<2000 &&
        (last.video!==video || (src && last.src && src!==last.src)))
      window.__youtoShortAdsSkipped = (Number(window.__youtoShortAdsSkipped)||0)+1;
    else if (last && last.used.includes('swipe') && now-last.at<1800 && (!video || !src || same)) return false;
    delete window.__youtoLastShortAd;
    return false;
  }
  if (same && (now-last.at<400 || last.attempt>=3)) return false;

  const down = deck && [...deck.querySelectorAll('#navigation-button-down button,button#navigation-button-down')]
      .find(b => !b.closest(frames) && enabled(b));
  const used = same ? last.used : [];
  let action;
  if (skip && !used.includes('skip')) {
    skip.click();
    action='skip';
  } else if (down && !used.includes('next')) {
    down.click();
    action='next';
  } else if (modern) {
    // The mobile carousel moves a single slot by transform. Require the ad-specific
    // metadata and its visible badge on this very video, never a creator disclosure.
    if (typeof allowShortsSwipe==='undefined' || !allowShortsSwipe || !video || !src ||
        used.includes('swipe') || ![...item.querySelectorAll(adBadge)].some(e=>e.closest(adMetadata)&&belongs(e))) return false;
    const hit=document.elementFromPoint(innerWidth*.5,innerHeight*.6);
    const overlay='reels-player-overlay-layout-view-model,.ytwReelsPlayerOverlayLayoutViewModelHost';
    if (!hit || !hit.closest(overlay) || !item.contains(hit) ||
        hit.closest('a,[href],button,[role=link],input,[role=slider],form,iframe,[onclick],[contenteditable],'+adMetadata+','+adBadge)) return false;
    const button=hit.closest('[role=button]');
    if (button && !(button.matches(overlay) && centered(button))) return false;
    action='swipe';
  } else {
    // Never click the card or its CTA. Keep scrolling inside this Shorts sequence.
    const next = candidates.find(e => {
      const r=e.getBoundingClientRect();
      return e!==item && (deck ? e.closest(decks)===deck : e.parentElement===item.parentElement) &&
             !e.closest(dialogs) && e.matches(cards+','+slots) &&
             r.width>=120 && r.height>=160 && r.left<innerWidth/2 && r.right>innerWidth/2 &&
             r.top>=innerHeight/2 && r.top<=innerHeight*1.5 && visible(e);
    });
    if (next && !used.includes('scroll')) {
      const top=next.getBoundingClientRect().top;
      next.scrollIntoView({behavior:'instant',block:'center',inline:'nearest'});
      if (next.getBoundingClientRect().top<top-1) action='scroll';
    }
    // A virtualized snap list may not mount the next reel until the container moves.
    if (!action && deck && !used.includes('snap') && deck.scrollHeight-deck.scrollTop>=deck.clientHeight*1.9 &&
        deck.clientHeight>=innerHeight*.65 && /^y\s/.test(getComputedStyle(deck).scrollSnapType)) {
      const before=deck.scrollTop;
      deck.scrollBy({top:deck.clientHeight,behavior:'instant'});
      if (deck.scrollTop>before+1) action='snap';
    }
    // Transform-based mobile decks may have no scrollable parent or on-screen Next button.
    if (!action && deck && !used.includes('key') && typeof KeyboardEvent==='function') {
      const key=new KeyboardEvent('keydown',{key:'ArrowDown',code:'ArrowDown',keyCode:40,which:40,bubbles:true,cancelable:true});
      deck.dispatchEvent(key);
      action='key';
    }
  }
  if (!action) return false;
  window.__youtoLastShortAd={item,path,video,src,at:now,attempt:used.length+1,used:used.concat(action)};
  window.__youtoShortAdActions=(Number(window.__youtoShortAdActions)||0)+1;
  return action==='swipe' ? 'swipe' : true;
})()
