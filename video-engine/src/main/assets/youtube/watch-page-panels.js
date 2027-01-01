(function () {
  if (window.__youtoWatchPanelsInstalled) return;
  window.__youtoWatchPanelsInstalled = true;

  var lastOpen = null;
  var autoOpenedVideo = '';
  var descriptionRequestedAt = 0;
  var lastDescriptionPanelSeenAt = 0;
  var manualPanelRequest = '';
  var manualPanelRequestedAt = 0;
  var lastSheetSeenAt = 0;
  var lastSeenVideo = '';
  var panelSelector = '.ytSpecBottomSheetLayoutHost,.engagement-panel-container,ytm-engagement-panel,ytm-engagement-panel-section-list-renderer,ytm-bottom-sheet-renderer,tp-yt-paper-dialog,[role="dialog"][aria-modal="true"]';
  var commentsEntrySelector = 'ytm-comments-entry-point-header-renderer,ytm-comments-entry-point-teaser-renderer,ytm-comments-entry-point-renderer,ytm-comments-entry-point,comments-entry-point-teaser-view-model,yt-comment-teaser-carousel-item-view-model';
  var chipSelector = 'ytm-feed-filter-chip-bar-renderer,ytd-feed-filter-chip-bar-renderer,ytm-chip-cloud-renderer,ytm-chip-cloud-chip-renderer,yt-chip-cloud-renderer,yt-chip-cloud-chip-renderer,.feed-filter-chip-bar,[class*="feed-filter-chip"]';
  var hiddenChipRows = new Map();
  var hiddenPageMetadata = new Map();
  var hiddenEmbeddedPlayerRows = new Map();
  var fittedPanel = null;
  var pageMetadataSelector = 'ytm-slim-video-metadata-section-renderer,ytm-watch-metadata,ytm-watch-metadata-renderer,ytm-video-primary-info-renderer,ytm-video-metadata-renderer,ytm-video-metadata-section-renderer';

  function setPageMetadataHidden(hidden, panel) {
    if (hidden) {
      allDeep(document, pageMetadataSelector).forEach(function (node) {
        if (!node || hiddenPageMetadata.has(node)) return;
        hiddenPageMetadata.set(node, {
          value: node.style.getPropertyValue('visibility'),
          priority: node.style.getPropertyPriority('visibility')
        });
        // Keep the original layout height so opening/closing More does not
        // jump the watch page. The foreground sheet remains fully interactive.
        node.style.setProperty('visibility', 'hidden', 'important');
      });
      return;
    }
    hiddenPageMetadata.forEach(function (saved, node) {
      if (saved.value) node.style.setProperty('visibility', saved.value, saved.priority);
      else node.style.removeProperty('visibility');
    });
    hiddenPageMetadata.clear();
  }

  function allDeep(root, query, out) {
    out = out || [];
    if (!root) return out;
    var nodes = [];
    try {
      root.querySelectorAll(query).forEach(function (node) { out.push(node); });
      nodes = root.querySelectorAll('*');
    } catch (_) {}
    nodes.forEach(function (node) {
      if (node.shadowRoot) allDeep(node.shadowRoot, query, out);
    });
    return out;
  }

  function visible(node) {
    if (!node) return false;
    var rect = node.getBoundingClientRect();
    var style = getComputedStyle(node);
    return rect.width > innerWidth * .7 && rect.height > 80 && rect.bottom > 0 && rect.top < innerHeight &&
      style.display !== 'none' && style.visibility !== 'hidden' && Number(style.opacity || 1) > .02;
  }

  function isExpandedContent(node) {
    if (!visible(node)) return false;
    var rect = node.getBoundingClientRect();
    var label = ((node.getAttribute('aria-label') || '') + ' ' + (node.innerText || node.textContent || '')).toLowerCase();
    return /comment|description|comments|video description/.test(label) &&
      rect.height > Math.max(180, innerHeight * .20) && rect.bottom > innerHeight * .75;
  }

  function setHomeChipRowsHidden(hidden) {
    if (hidden) {
      allDeep(document, chipSelector).forEach(function (node) {
        if (!node || hiddenChipRows.has(node)) return;
        hiddenChipRows.set(node, {
          value: node.style.getPropertyValue('display'),
          priority: node.style.getPropertyPriority('display')
        });
        node.style.setProperty('display', 'none', 'important');
      });
      return;
    }
    hiddenChipRows.forEach(function (saved, node) {
      if (saved.value) node.style.setProperty('display', saved.value, saved.priority);
      else node.style.removeProperty('display');
    });
    hiddenChipRows.clear();
  }

  function setEmbeddedPagePlayerHidden(hidden) {
    var selector = 'ytm-player,#player-container-id,#player,#player-placeholder,.player-placeholder,.player-container,ytm-miniplayer,ytm-playlist-panel-renderer,ytm-playlist-panel,ytm-compact-playlist-renderer,ytd-playlist-panel-renderer';
    if (hidden) {
      allDeep(document, selector).forEach(function (node) {
        if (!node || hiddenEmbeddedPlayerRows.has(node)) return;
        hiddenEmbeddedPlayerRows.set(node, {
          value: node.style.getPropertyValue('display'),
          priority: node.style.getPropertyPriority('display')
        });
        node.style.setProperty('display', 'none', 'important');
      });
      return;
    }
    hiddenEmbeddedPlayerRows.forEach(function (saved, node) {
      if (saved.value) node.style.setProperty('display', saved.value, saved.priority);
      else node.style.removeProperty('display');
    });
    hiddenEmbeddedPlayerRows.clear();
  }

  function isWatchVideoPage() {
    return location.pathname.indexOf('/watch') !== -1 && /(?:^|&)v=/.test(location.search.replace(/^\?/, ''));
  }

  // Some mobile comment rows use one large button. The thumbs are only icons
  // inside it. Let YouTube open its own menu, then route the user's explicit
  // thumb tap to the corresponding action in that same, newly opened menu.
  // Native toggle buttons, comment text, replies and the overflow menu pass through.
  function installCommentActions() {
    var item = '.bottom-sheet-comment-menu-item ytm-toggle-menu-service-item-renderer button.menu-item-button';
    var sheet = '.bottom-sheet-content-without-icon,.ytSpecBottomSheetLayoutHost,ytm-bottom-sheet-renderer,[role="menu"],[role="dialog"]';
    var pending = null;
    function clear() {
      if (!pending) return;
      pending.observer.disconnect();
      clearTimeout(pending.timeout);
      cancelAnimationFrame(pending.frame);
      pending = null;
    }
    function visibleButton(b) {
      var r=b.getBoundingClientRect();
      return b.isConnected && !b.disabled && b.getAttribute('aria-disabled')!=='true' &&
        r.width>0 && r.height>0 && getComputedStyle(b).visibility==='visible';
    }
    function meaning(b) {
      var text=(b.innerText || b.getAttribute('aria-label') || '').trim().replace(/\s+/g,' ').toLowerCase();
      if (/^(like(?: this comment)?|unlike|remove like|remove your like|पसंद|पसंद करें|पसंद हटाएं|إعجاب|إزالة الإعجاب)$/.test(text)) return 0;
      if (/^(dislike(?: this comment)?|undo dislike|remove dislike|remove your dislike|नापसंद|नापसंद करें|नापसंद हटाएं|عدم إعجاب|إزالة عدم الإعجاب)$/.test(text)) return 1;
      return -1;
    }
    function scan(ticket) {
      if (pending!==ticket) return;
      ticket.frame=0;
      if (document.hidden || ticket.page!==location.href || !ticket.row.isConnected ||
          (ticket.sheet && !ticket.sheet.isConnected) ||
          !ticket.row.contains(ticket.icon) || performance.now()-ticket.at>1200) { clear();return; }
      var actions=[null,null];
      for (var b of document.querySelectorAll(item)) {
        if (ticket.old.has(b) || !visibleButton(b)) continue;
        // Reply and Report are non-toggle items with different parent elements.
        // They must never compete with the two labeled actions in this menu.
        var parent=b.closest(sheet);
        if (!parent || (ticket.sheet && ticket.sheet!==parent)) { clear();return; }
        ticket.sheet=parent;
        var action=meaning(b);
        if (action<0) continue;
        if (actions[action]) { clear();return; }
        actions[action]=b;
      }
      // Require both actions. Never use menu position, guess an unlabeled
      // option, change displayed counts or handle a second tap automatically.
      if (!actions[0] || !actions[1]) return;
      var button=actions[ticket.action];
      var r=button.getBoundingClientRect(),hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);
      if (!hit || !button.contains(hit)) { queueScan(ticket);return; }
      clear();
      button.click();
    }
    function queueScan(ticket) {
      if (pending===ticket && !ticket.frame) ticket.frame=requestAnimationFrame(function(){scan(ticket);});
    }
    // WebView highlights a single large native button around the entire comment.
    // Suppress that tap paint before touch-down. Keep focus rings and replies intact.
    var style=document.createElement('style');
    style.textContent=
      'ytm-comment-renderer button.YtmCommentRendererContent,'+
      'ytm-comment-renderer .YtmCommentRendererIcons,'+
      'ytm-comment-renderer .YtmCommentRendererIcons *{-webkit-tap-highlight-color:transparent!important}'+
      'ytm-comment-renderer button[data-youto-thumb-row],'+
      'ytm-comment-renderer button[data-youto-thumb-row]::before,'+
      'ytm-comment-renderer button[data-youto-thumb-row]::after,'+
      'ytm-comment-renderer:has(>button[data-youto-thumb-row]):is(:hover,:active),'+
      'button[data-youto-thumb-row]>yt-touch-feedback-shape :is(.ytSpecTouchFeedbackShapeHoverEffect,.ytSpecTouchFeedbackShapeFill,.ytSpecTouchFeedbackShapeStroke)'+
      '{background:transparent!important;box-shadow:none!important}'+
      'ytm-comment-renderer .YtmCommentRendererIcons[data-youto-thumb-press]'+
      '{background-color:rgba(128,128,128,.23)!important;border-radius:24px!important}';
    (document.head||document.documentElement).appendChild(style);
    var pressed=null,lastRow=null,releaseTimer;
    function releasePress(){
      if(pressed)pressed.removeAttribute('data-youto-thumb-press');
      pressed=null;
      clearTimeout(releaseTimer);
    }
    function resetPress(){
      releasePress();
      if(lastRow)lastRow.removeAttribute('data-youto-thumb-row');
      lastRow=null;
    }
    function thumb(event){
      if(!event.isTrusted || event.defaultPrevented || event.button!==0 || !isWatchVideoPage() || !event.target.closest)return null;
      var icon=event.target.closest('.YtmCommentRendererIcons');
      var row=icon && icon.closest('button.YtmCommentRendererContent');
      var host=row && row.closest('ytm-comment-renderer');
      if (!host || icon.closest('button,[role="button"],a')!==row ||
          icon.querySelector('button,[role="button"],a') || icon.hasAttribute('aria-pressed')) return null;
      var details=icon.closest('.YtmCommentRendererDetails');
      if (!details || !row.contains(details)) return null;
      var icons=Array.from(details.querySelectorAll('.YtmCommentRendererIcons'));
      var action=icons.indexOf(icon);
      // On this mobile layout only the two vote icons expose selection state.
      // If YouTube changes the structure, let its original button handle it.
      var toggle='c3-icon.YtmCommentRendererActionIcon[data-selected]';
      if (action<0 || action>1 || icons.length<2 || !icons[0].querySelector(toggle) ||
          !icons[1].querySelector(toggle) || icons.slice(2).some(function(other){return !!other.querySelector(toggle);})) return null;
      return {row:row,icon:icon,action:action,host:host};
    }
    window.addEventListener('pointerdown',function(event){
      clear();resetPress();
      if(!event.isPrimary)return;
      var target=thumb(event);
      if(!target)return;
      pressed=target.icon;
      lastRow=target.row;
      lastRow.setAttribute('data-youto-thumb-row','');
      pressed.setAttribute('data-youto-thumb-press','');
      releaseTimer=setTimeout(releasePress,700);
    },true);
    window.addEventListener('pointerup',releasePress,true);
    window.addEventListener('pointercancel',releasePress,true);
    function cancelGesture(){clear();resetPress();}
    window.addEventListener('keydown',cancelGesture,true);
    window.addEventListener('pagehide',cancelGesture,true);
    document.addEventListener('visibilitychange',cancelGesture,true);
    window.addEventListener('click',function(event){
      // The one synchronous menu-open event belongs to this original thumb tap.
      if(pending && !event.isTrusted && pending.opening && event.target===pending.menu)return;
      clear();
      var target=thumb(event);
      if(!target)return;
      var icon=target.icon,row=target.row,action=target.action;
      var menu=target.host.querySelector('button.YtmCommentRendererMenu');
      if(!menu || menu.disabled || menu.closest('ytm-comment-renderer')!==target.host ||
         menu.hasAttribute('aria-pressed') || menu.closest('.YtmCommentRendererIcons') || !visibleButton(menu))return;
      var ticket={page:location.href,at:performance.now(),icon:icon,row:row,action:action,frame:0,
          old:new Set(Array.from(document.querySelectorAll(item)).filter(visibleButton))};
      pending=ticket;
      ticket.observer=new MutationObserver(function(){queueScan(ticket);});
      ticket.observer.observe(document.documentElement,{childList:true,subtree:true,attributes:true,
          attributeFilter:['class','hidden','aria-hidden','aria-label']});
      ticket.timeout=setTimeout(function(){if(pending===ticket)clear();},1200);
      // Route the specific thumb through the same comment's own overflow menu.
      // Never send a request directly or synthesize an updated selected state.
      event.preventDefault();
      event.stopImmediatePropagation();
      ticket.menu=menu;ticket.opening=true;
      try{menu.click();}finally{ticket.opening=false;}
      queueScan(ticket);
    },true);
  }
  installCommentActions();

  function actionMenu(node) {
    return !!node.querySelector('button.menu-item-button,ytm-menu-service-item-renderer,[role="menuitem"]') &&
      !node.querySelector('ytm-comment-thread-renderer,ytm-structured-description-content-renderer');
  }

  function findOpenSheet(candidates) {
    return candidates.filter(function (node) {
      if (!visible(node) || actionMenu(node) || !node.matches('.ytSpecBottomSheetLayoutHost,.engagement-panel-container,ytm-engagement-panel,ytm-engagement-panel-section-list-renderer,ytm-bottom-sheet-renderer,tp-yt-paper-dialog,[role="dialog"][aria-modal="true"]')) return false;
      var rect = node.getBoundingClientRect();
      var label = ((node.getAttribute('aria-label') || '') + ' ' + (node.innerText || node.textContent || '')).toLowerCase();
      // YouTube changes the sheet's top edge as it expands. Requiring it to
      // stay below the player misclassifies the expanded sheet as closed.
      var sheetSized = rect.height > Math.max(120, innerHeight * .12) && rect.bottom > innerHeight * .5;
      var comments = /comments?/.test(label) && sheetSized;
      var requestedComments = manualPanelRequest === 'comments' && sheetSized;
      // The mobile More sheet may contain only title/channel/summary text and
      // its label is localized. Once More was tapped, the visible bottom sheet
      // itself is the reliable signal for the entire drag/scroll lifecycle.
      var description = descriptionRequestedAt > 0 && sheetSized;
      return (comments || requestedComments || description) && rect.bottom > 0;
    }).sort(function (a, b) {
      return b.getBoundingClientRect().height - a.getBoundingClientRect().height;
    })[0] || null;
  }

  function fitPanelToPlayer(candidates, open) {
    if (!open) {
      if (fittedPanel) {
        fittedPanel.removeAttribute('data-youto-panel-expanded');
        fittedPanel.querySelectorAll('[data-youto-align]').forEach(function(n){n.removeAttribute('data-youto-align');});
      }
      fittedPanel = null;
      return;
    }

    var video = document.querySelector('video.html5-main-video') || document.querySelector('video');
    var player = document.querySelector('#player-container-id') || document.querySelector('ytm-player');
    var rect = video && video.getBoundingClientRect();
    var top = window.__youtoWatchBlocked ? 0 : rect && rect.height > 0 ? Math.max(0, rect.bottom) :
      (player ? Math.max(0, player.getBoundingClientRect().bottom) : 0);
    var target = candidates.filter(function (node) {
      return visible(node) && !actionMenu(node) && node.matches('.ytSpecBottomSheetLayoutHost,.engagement-panel-container,ytm-engagement-panel,ytm-bottom-sheet-renderer');
    }).sort(function (a, b) {
      return b.getBoundingClientRect().height - a.getBoundingClientRect().height;
    })[0];
    if (!target) {
      if (fittedPanel) {
        fittedPanel.removeAttribute('data-youto-panel-expanded');
        fittedPanel.querySelectorAll('[data-youto-align]').forEach(function(n){n.removeAttribute('data-youto-align');});
      }
      fittedPanel = null;
      return;
    }
    if (fittedPanel && fittedPanel !== target) fittedPanel.removeAttribute('data-youto-panel-expanded');

    var root = target.getRootNode();
    if (!root || !root.querySelector) root = document;
    var style = root.querySelector('style[data-youto-panel-fit]');
    if (!style) {
      style = document.createElement('style');
      style.setAttribute('data-youto-panel-fit', '');
      (root.head || root).appendChild(style);
    }
    var css = '[data-youto-panel-expanded="1"]{position:fixed!important;left:0!important;right:0!important;top:var(--youto-panel-top)!important;bottom:0!important;width:100%!important;height:auto!important;max-height:none!important}[data-youto-panel-expanded="1"][data-youto-description]{z-index:1000!important}';
    // The description has a second, independently sized draggable container.
    // Fit only this sheet, leaving comment editors and other dialogs untouched.
    var desc = target.matches('.video-description-ep-identifier') ||
      target.querySelector('.video-description-ep-identifier,ytm-structured-description-content-renderer');
    var scope = '[data-youto-panel-expanded="1"][data-youto-description]';
    css += scope+' '+'.video-description-ep-identifier,'+scope+' .engagement-panel-section-list-background,'+
      scope+' .engagement-panel-container{height:100%!important;max-height:100%!important;min-height:0!important}'+
      scope+' .engagement-panel-content-wrapper{min-height:0!important;overflow-y:auto!important;overscroll-behavior:contain}'+
      scope+' .engagement-panel-container[data-youto-align]{transform:translateY(0)!important}';
    if(style.textContent!==css)style.textContent=css;
    target.toggleAttribute('data-youto-description',!!desc);
    var box=desc&&target.querySelector('.engagement-panel-container');
    if(box&&!dragging&&!box.hasAttribute('data-youto-align')&&Date.now()-descriptionRequestedAt>320){
      var gap=box.getBoundingClientRect().top-target.getBoundingClientRect().top;
      if(gap>8&&gap<innerHeight*.85)box.setAttribute('data-youto-align','');
    }
    if(target.style.getPropertyValue('--youto-panel-top')!==top+'px')target.style.setProperty('--youto-panel-top',top+'px');
    target.setAttribute('data-youto-panel-expanded', '1');
    fittedPanel = target;
  }

  var dragging=false;
  document.addEventListener('pointerdown',function(e){
    if(!fittedPanel||!fittedPanel.contains(e.target))return;
    dragging=true;
    var box=fittedPanel.querySelector('[data-youto-align]');
    if(box&&e.target.closest('.engagement-panel-drag-container'))box.removeAttribute('data-youto-align');
  },true);
  function settle(){if(dragging){dragging=false;setTimeout(check,380);}}
  document.addEventListener('pointerup',settle,true);
  document.addEventListener('pointercancel',settle,true);
  window.addEventListener('resize',function(){if(fittedPanel)requestAnimationFrame(check);});
  function resetPanelForVideo(videoId) {
    if (!videoId) return;
    if (!lastSeenVideo) {
      lastSeenVideo = videoId;
      return;
    }
    if (lastSeenVideo === videoId) return;
    lastSeenVideo = videoId;
    // A panel belongs to the video that opened it. Clear its pinned geometry
    // when YouTube changes videos so the next video's title/description can show.
    descriptionRequestedAt = 0;
    lastDescriptionPanelSeenAt = 0;
    manualPanelRequest = '';
    manualPanelRequestedAt = 0;
    lastSheetSeenAt = 0;
    setPageMetadataHidden(false);
    autoOpenedVideo = videoId; // Avoid reopening the sheet over a newly selected video's details.
    try {
      if (window.YoutoWatchLayout && window.YoutoWatchLayout.panelChanged)
        window.YoutoWatchLayout.panelChanged(false);
      if (window.YoutoWatchLayout && window.YoutoWatchLayout.changed)
        window.YoutoWatchLayout.changed();
    } catch (_) {}
  }

  document.addEventListener('click', function (event) {
    var path = event.composedPath ? event.composedPath() : [event.target];
    var clickedClose = path.some(function (node) {
      return node && node.getAttribute && /close/i.test(node.getAttribute('aria-label') || '');
    });
    if (clickedClose) {
      descriptionRequestedAt = 0;
      lastDescriptionPanelSeenAt = 0;
      manualPanelRequest = '';
      manualPanelRequestedAt = 0;
      lastSheetSeenAt = 0;
      setPageMetadataHidden(false);
      try { if (window.YoutoWatchLayout && window.YoutoWatchLayout.panelChanged) window.YoutoWatchLayout.panelChanged(false); } catch (_) {}
      window.setTimeout(check, 100);
      return;
    }
    var inVideoMetadata = path.some(function (node) {
      return node && node.matches && node.matches('ytm-slim-video-metadata-section-renderer,ytm-watch-metadata,ytm-video-metadata-renderer,ytm-video-primary-info-renderer');
    });
    var clickedMore = path.some(function (node) {
      if (!node || !node.getAttribute) return false;
      var label = (node.getAttribute('aria-label') || node.innerText || node.textContent || '').trim().toLowerCase();
      return /^(more|show more)(\b|$)/.test(label);
    });
    if (inVideoMetadata && clickedMore && !fittedPanel) {
      descriptionRequestedAt = Date.now();
      lastDescriptionPanelSeenAt = 0;
      manualPanelRequest = 'description';
      manualPanelRequestedAt = Date.now();
      lastSheetSeenAt = 0;
      setPageMetadataHidden(true);
      try { if (window.YoutoWatchLayout && window.YoutoWatchLayout.panelChanged) window.YoutoWatchLayout.panelChanged(true); } catch (_) {}
      window.setTimeout(check, 100);
      return;
    }
    var clickedComments = path.some(function (node) {
      return node && node.matches && node.matches(commentsEntrySelector);
    });
    if (clickedComments) {
      manualPanelRequest = 'comments';
      manualPanelRequestedAt = Date.now();
      lastSheetSeenAt = 0;
      try { if (window.YoutoWatchLayout && window.YoutoWatchLayout.panelChanged) window.YoutoWatchLayout.panelChanged(true); } catch (_) {}
      window.setTimeout(check, 100);
    }
  }, true);

  function check() {
    setEmbeddedPagePlayerHidden(!!window.__youtoWatchBlocked);
    var videoId = '';
    try { videoId = new URL(location.href).searchParams.get('v') || ''; } catch (_) {}
    resetPanelForVideo(videoId);
    var candidates = allDeep(document, panelSelector);
    var descriptionSheetOpen = candidates.some(function (node) {
      var rect = node.getBoundingClientRect();
      return visible(node) && rect.height > Math.max(120, innerHeight * .12) && rect.bottom > innerHeight * .72 && /description|video description/i.test((node.getAttribute('aria-label') || '') + ' ' + (node.innerText || node.textContent || ''));
    });
    var commentsOpen = candidates.some(function (node) {
      var rect = node.getBoundingClientRect();
      return visible(node) && rect.height > Math.max(120, innerHeight * .12) && rect.bottom > innerHeight * .72 && /comments?/i.test((node.getAttribute('aria-label') || '') + ' ' + (node.innerText || node.textContent || ''));
    });
    var panel = findOpenSheet(candidates);
    if (panel || commentsOpen || descriptionSheetOpen) {
      if (manualPanelRequest) {
        manualPanelRequestedAt = Date.now();
        lastSheetSeenAt = Date.now();
      }
    } else if (manualPanelRequest) {
      var now = Date.now();
      if ((lastSheetSeenAt && now - lastSheetSeenAt > 1200) || (!lastSheetSeenAt && now - manualPanelRequestedAt > 2500)) {
        manualPanelRequest = '';
        manualPanelRequestedAt = 0;
        lastSheetSeenAt = 0;
        if (descriptionRequestedAt && !lastDescriptionPanelSeenAt) descriptionRequestedAt = 0;
      }
    }
    // When More is open, hide the page's copy of the metadata behind it. Keep
    // the request pinned until YouTube's sheet actually disappears, so scrolling
    // its description cannot reveal a second title underneath.
    var actualDescriptionOpen = descriptionSheetOpen || (!!panel && descriptionRequestedAt > 0);
    var descriptionOpen = actualDescriptionOpen || manualPanelRequest === 'description';
    // Do not treat the pending click request as proof that the sheet is still
    // visible. A swipe dismissal does not fire the close button; refreshing
    // this timestamp while only the request flag remains would keep the page
    // metadata hidden forever and make later sheets look like descriptions.
    if (actualDescriptionOpen) lastDescriptionPanelSeenAt = Date.now();
    else if (descriptionRequestedAt > 0 && lastDescriptionPanelSeenAt > 0 && Date.now() - lastDescriptionPanelSeenAt > 1500) {
      // A swipe can dismiss the sheet without firing its close button. Release
      // the background title only after the sheet has actually disappeared.
      descriptionRequestedAt = 0;
      lastDescriptionPanelSeenAt = 0;
    }
    var commentsOrDescriptionOpen = commentsOpen || descriptionOpen || (!!panel && manualPanelRequest === 'comments');
    fitPanelToPlayer(candidates, commentsOrDescriptionOpen);
    // Let YouTube position and animate its own native sheets. Injecting a
    // repeated synthetic swipe here can scroll the page behind the sheet and
    // push both Comments and More below the visible viewport.
    // YouTube's home feed chips can leak into the recommendations section on
    // watch pages. Hide them for the whole watch route, not just while a sheet
    // is open; restore their original display values after navigating Home.
    setHomeChipRowsHidden(isWatchVideoPage() || commentsOrDescriptionOpen);
    setPageMetadataHidden(descriptionOpen, panel);
    var dialogOpen = candidates.some(function (node) {
      return visible(node) && node.matches && node.matches('tp-yt-paper-dialog,[role="dialog"][aria-modal="true"]');
    });
    var open = commentsOrDescriptionOpen || dialogOpen || !!manualPanelRequest;
    if (open === lastOpen) return;
    lastOpen = open;
    try {
      if (window.YoutoWatchLayout && window.YoutoWatchLayout.panelChanged)
        window.YoutoWatchLayout.panelChanged(open);
    } catch (_) {}
  }

  // Observe YouTube's actual expanded sheet content. Leave its native position,
  // animation, scrolling, and drag behavior untouched.
  check();
  window.setInterval(check, 300);
})();
