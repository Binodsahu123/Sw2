(function (address) {
  const page = new URL(location.href), requested = new URL(address);
  const list = requested.searchParams.get('list'), current = requested.searchParams.get('v');
  const onList = (url,id)=>url.pathname==='/playlist' && url.searchParams.get('list')===id;
  let queue=window.__youtoQueue;
  // A single YouTube document can be reused for a different playlist.
  if (queue && !onList(page,queue.list)) { queue.dispose(); queue=null; }
  if (!list || !onList(page,list)) return null;
  const selector = 'ytm-playlist-video-renderer,ytd-playlist-video-renderer,ytm-playlist-video-list-renderer ytm-video-with-context-renderer';
  function track(a, index) {
    if (!a) return null;
    let link;
    try{link=new URL(a.href,location.href);}catch(_){return null;}
    const params=link.searchParams;
    const video = params.get('v');
    if (link.protocol !== 'https:' || !/(^|\.)youtube\.com$/.test(link.hostname) ||
        link.pathname !== '/watch' || !/^[-\w]{11}$/.test(video || '') ||
        (params.has('list') && params.get('list') !== list)) return null;
    return 'https://m.youtube.com/watch?v=' + video + '&list=' + encodeURIComponent(list) +
      '&index=' + (/^[1-9]\d{0,8}$/.test(params.get('index')) ? params.get('index') : index);
  }
  function collect() {
    let rows = Array.from(document.querySelectorAll(selector));
    if (!rows.length) {
      const links = Array.from(document.querySelectorAll('a[href*="watch"]')).filter(a=>{
        if(a.closest('yt-page-header-renderer,yt-page-header-view-model,button-view-model,ytm-playlist-header-renderer'))return false;
        try{return new URL(a.href,location.href).searchParams.get('list')===list;}catch(_){return false;}
      });
      rows = Array.from(new Set(links.map(a=>a.closest('ytm-media-item,ytm-video-with-context-renderer,yt-lockup-view-model,ytm-compact-video-renderer')||a)));
    }
    return rows.map((node,i)=>{
      const a = node.matches('a') ? node : node.querySelector('a[href*="watch"]');
      const url=track(a,i+1);
      const index=url?Number(new URL(url).searchParams.get('index')):i+1;
      return {node,url,index,slot:queue.order.get(index)||index};
    });
  }
  if (!queue) {
    const style = document.createElement('style');
    // Android WebView can leave the last tapped lockup hovered after autoplay.
    // Paint playback state on the row itself. Keep menu and keyboard focus usable.
    style.textContent = `
      html{overflow-anchor:none}
      ytm-app,ytm-browse,ytm-app .page-container{padding-top:0!important}
      ytm-browse{padding-bottom:56px!important}
      ytm-header,ytm-pivot-bar-renderer,ytm-mobile-topbar-renderer{display:none!important}
      [data-youto-row]{background:transparent!important;box-shadow:none!important;border-radius:9px}
      [data-youto-row],[data-youto-row] a[href*="watch"]{-webkit-tap-highlight-color:transparent!important}
      [data-youto-row] .ytSpecTouchFeedbackShapeHoverEffect,
      [data-youto-row] .ytSpecTouchFeedbackShapeFill,
      [data-youto-row] .ytSpecTouchFeedbackShapeStroke,
      [data-youto-row].ytLockupViewModelHost::before,
      [data-youto-row].ytLockupViewModelHost::after,
      [data-youto-row] .ytLockupViewModelHost::before,
      [data-youto-row] .ytLockupViewModelHost::after,
      [data-youto-row] .ytLockupViewModelHost{background:transparent!important;box-shadow:none!important}
      [data-youto-queue-heading]{display:none!important}
      [data-youto-row][data-youto-playing]{background:#404040!important}
      [data-youto-position]{position:relative!important;padding-left:29px!important;box-sizing:border-box!important}
      [data-youto-grip]{position:absolute!important;left:0;top:50%;transform:translateY(-50%);width:29px;height:52px;
        display:grid;place-items:center;cursor:grab;touch-action:none;user-select:none;-webkit-user-select:none;
        background:transparent;color:inherit;border:0;padding:0;z-index:3;opacity:.65;-webkit-tap-highlight-color:transparent}
      [data-youto-grip]::before{content:'';width:13px;height:5px;border-block:2px solid currentColor;border-radius:1px}
      [data-youto-grip]:focus-visible{outline:2px solid currentColor;outline-offset:-2px}
      [data-youto-offset],[data-youto-moving],[data-youto-yield]{
        transform:translate3d(0,calc(var(--youto-offset,0px) + var(--youto-drag,0px)),0)!important}
      [data-youto-moving]{z-index:20!important;background:var(--yt-spec-base-background,Canvas)!important;box-shadow:0 5px 18px #0003!important}
      [data-youto-moving] [data-youto-grip]{opacity:1;cursor:grabbing}
      @media(prefers-reduced-motion:no-preference){[data-youto-yield]{transition:transform 145ms ease-out!important}}
      [data-youto-move-menu]{position:fixed;z-index:2147483647;display:flex;gap:2px;padding:4px;background:Canvas;
        color:CanvasText;box-shadow:0 3px 18px #0004;border-radius:14px}
      [data-youto-move-menu] button{border:0;border-radius:10px;background:transparent;color:inherit;padding:12px;font:500 14px sans-serif}
      [data-youto-move-menu] button:disabled{opacity:.35}
      [data-youto-row] a:focus-visible{outline:2px solid currentColor;outline-offset:-2px}
      @media(prefers-color-scheme:light){
        html:not([dark]) [data-youto-row][data-youto-playing]{background:rgba(128,128,128,.38)!important}
      }
    `;
    document.head.appendChild(style);
    let frame=null,observer,drag=null,menu=null,ignoreGrip=null;
    const handlers={};
    function listen(type,fn){
      handlers[type]=fn;
      window.addEventListener(type,fn,true);
    }
    function schedule(){
      if(frame!==null)return;
      frame=requestAnimationFrame(()=>{
        frame=null;
        if(currentList()&&!drag)queue.paint(collect(),true);
      });
    }
    const sizes=typeof ResizeObserver==='function'?new ResizeObserver(schedule):null;
    const observed=new Set();
    function watchSizes(rows){
      if(!sizes)return;
      const nodes=new Set(rows.map(row=>row.node));
      for(const node of observed)if(!nodes.has(node)){sizes.unobserve(node);observed.delete(node);}
      for(const node of nodes)if(!observed.has(node)){sizes.observe(node);observed.add(node);}
    }
    function closeMenu(){
      if(menu)menu.remove();
      menu=null;
    }
    function adjacent(rows,from,to){
      const a=rows[from],b=rows[to];
      return !!(a&&b&&a.url&&b.url&&b.slot-a.slot===to-from);
    }
    function move(rows,from,to){
      if(from===to||!currentList())return;
      const first=Math.min(from,to),last=Math.max(from,to);
      for(let i=first;i<last;i++)if(!adjacent(rows,i,i+1))return;
      // Keep original source indexes in links, even for duplicate video IDs.
      // Only change the local mapping from those indexes to display slots.
      const slots=rows.map(r=>r.slot),result=rows.slice();
      result.splice(to,0,result.splice(from,1)[0]);
      for(let i=first;i<=last;i++){
        const id=result[i].index;
        if(id===slots[i])queue.order.delete(id);else queue.order.set(id,slots[i]);
      }
      queue.paint(collect(),true,true);
    }
    function step(grip,delta){
      const rows=queue.rows,from=rows.findIndex(r=>r.node===grip.parentElement);
      if(adjacent(rows,from,from+delta))move(rows,from,from+delta);
      if(grip.isConnected)grip.focus({preventScroll:true});
    }
    function showMenu(grip){
      closeMenu();
      const rows=queue.rows,from=rows.findIndex(r=>r.node===grip.parentElement);
      const r=grip.getBoundingClientRect();
      menu=document.createElement('div');
      menu.setAttribute('data-youto-move-menu','');
      menu.setAttribute('role','group');menu.setAttribute('aria-label','Move song');
      for(const delta of [-1,1]){
        const b=document.createElement('button');b.type='button';
        b.textContent=delta<0?'Move up':'Move down';
        b.disabled=!adjacent(rows,from,from+delta);
        b.onclick=()=>{closeMenu();step(grip,delta);};
        menu.appendChild(b);
      }
      menu.style.left='10px';
      menu.style.top=Math.min(innerHeight-64,Math.max(8,r.top>66?r.top-56:r.bottom))+'px';
      document.body.appendChild(menu);
      const first=menu.querySelector('button:not(:disabled)');
      if(first)first.focus({preventScroll:true});
    }
    function preview(){
      const d=drag;
      d.frame=null;
      if(!currentList()||!d.grip.isConnected){finish(false);return;}
      const edge=Math.min(54,innerHeight/6);
      const velocity=Math.min(1,Math.max(-1,d.y<edge?(d.y-edge)/edge:
        d.y>innerHeight-edge?(d.y-innerHeight+edge)/edge:0));
      const before=scrollY;
      const canScroll=velocity<0?d.box[d.lo].top+d.scroll<before:d.box[d.hi].bottom+d.scroll>before+innerHeight;
      if(velocity&&canScroll)window.scrollBy(0,Math.round(velocity*13));
      const delta=d.y-d.start+scrollY-d.scroll,center=d.box[d.from].center+delta;
      let to=d.to;
      while(to<d.hi&&center>(d.box[to].center+d.box[to+1].center)/2+2)to++;
      while(to>d.lo&&center<(d.box[to].center+d.box[to-1].center)/2-2)to--;
      const offset=Math.max(d.box[d.lo].top-d.box[d.from].top,
        Math.min(d.box[d.hi].bottom-d.box[d.from].bottom,delta));
      d.rows[d.from].node.style.setProperty('--youto-drag',offset+'px');
      if(to!==d.to){
        for(let i=Math.min(d.from,d.to,to);i<=Math.max(d.from,d.to,to);i++){
          if(i===d.from)continue;
          const node=d.rows[i].node;
          const sign=i>=to&&i<d.from?1:i<=to&&i>d.from?-1:0;
          node.setAttribute('data-youto-yield','');
          node.style.setProperty('--youto-drag',sign*d.box[d.from].height+'px');
        }
        d.to=to;
      }
      if(scrollY!==before)d.frame=requestAnimationFrame(preview);
    }
    function finish(commit){
      const d=drag;if(!d)return;
      drag=null;
      if(d.frame!==null)cancelAnimationFrame(d.frame);
      if(d.grip.hasPointerCapture?.(d.id))d.grip.releasePointerCapture(d.id);
      if(d.moved)ignoreGrip=d.grip;
      for(const r of d.rows){
        r.node.removeAttribute('data-youto-moving');
        r.node.removeAttribute('data-youto-yield');
        r.node.style.removeProperty('--youto-drag');
      }
      if(commit&&d.moved&&d.from!==d.to&&d.grip.isConnected)move(d.rows,d.from,d.to);
      else if(window.__youtoQueue===queue)schedule();
    }
    function start(e){
      if(menu&&!menu.contains(e.target))closeMenu();
      if(drag){finish(false);return;}
      ignoreGrip=null;
      const grip=e.target.closest?.('[data-youto-grip]');
      if(!grip||!e.isTrusted||e.button!==0||e.isPrimary===false||!currentList())return;
      const rows=queue.rows,from=rows.findIndex(r=>r.node===grip.parentElement);
      if(from<0)return;
      e.stopImmediatePropagation();
      let lo=from,hi=from;
      while(adjacent(rows,lo,lo-1))lo--;
      while(adjacent(rows,hi,hi+1))hi++;
      const box=rows.map(r=>{
        const b=r.node.getBoundingClientRect();
        return {top:b.top,bottom:b.bottom,height:b.height,center:b.top+b.height/2};
      });
      drag={grip,rows,from,to:from,id:e.pointerId,start:e.clientY,y:e.clientY,scroll:scrollY,
        lo,hi,box,moved:false,frame:null};
      try{grip.setPointerCapture(e.pointerId);}catch(_){}
    }
    function pointer(e){
      if(!drag||e.pointerId!==drag.id)return;
      e.stopImmediatePropagation();
      if(e.type==='pointercancel'||e.type==='lostpointercapture'){finish(false);return;}
      drag.y=e.clientY;
      if(!drag.moved&&Math.abs(drag.y-drag.start)>5){
        drag.moved=true;
        drag.rows[drag.from].node.setAttribute('data-youto-moving','');
      }
      if(e.type==='pointerup'){
        if(drag.moved){
          if(drag.frame!==null)cancelAnimationFrame(drag.frame);
          preview();
        }
        finish(true);
      }else if(drag.moved&&drag.frame===null)drag.frame=requestAnimationFrame(preview);
    }
    function currentList(){
      if (window.__youtoQueue!==queue) return false;
      if (onList(new URL(location.href),list)) return true;
      dispose();
      return false;
    }
    function click(e){
      if (!currentList()) return;
      // Android may retarget the trailing click to a row after capture is released.
      if(ignoreGrip&&e.isTrusted){
        ignoreGrip=null;e.preventDefault();e.stopImmediatePropagation();return;
      }
      const grip=e.target.closest?.('[data-youto-grip]');
      if(grip){
        e.preventDefault();e.stopImmediatePropagation();
        if(e.isTrusted)showMenu(grip);
        return;
      }
      if (!e.isTrusted || !e.target.closest || e.target.closest('button,[role=button],ytm-menu-renderer')) return;
      const entry=collect().find(item=>item.node.contains(e.target));
      if (!entry || !entry.url) return;
      e.preventDefault(); e.stopImmediatePropagation();
      YoutoRelatedLink.openLink(entry.url);
    }
    function dispose(){
      if (window.__youtoQueue!==queue) return;
      delete window.__youtoQueue;
      finish(false);closeMenu();
      if(observer)observer.disconnect();
      if(sizes)sizes.disconnect();
      if(frame!==null)cancelAnimationFrame(frame);
      for(const [type,fn] of Object.entries(handlers))window.removeEventListener(type,fn,true);
      document.querySelectorAll('[data-youto-grip]').forEach(n=>n.remove());
      document.querySelectorAll('[data-youto-row]').forEach(n=>n.style.removeProperty('--youto-offset'));
      for(const attr of ['data-youto-row','data-youto-playing','data-youto-queue-heading','data-youto-position','data-youto-offset'])
        document.querySelectorAll('['+attr+']').forEach(node=>node.removeAttribute(attr));
      style.remove();
    }
    queue=window.__youtoQueue={list,dispose,order:new Map(),rows:[],watchSizes,isDragging:()=>!!drag};
    listen('click',click);listen('popstate',currentList);listen('pagehide',dispose);
    listen('pointerdown',start);
    for(const type of ['pointermove','pointerup','pointercancel','lostpointercapture'])listen(type,pointer);
    listen('scroll',closeMenu);
    listen('blur',e=>{if(e.target===window){finish(false);closeMenu();}});
    listen('keydown',e=>{
      ignoreGrip=null;
      if(e.key==='Escape'){finish(false);closeMenu();return;}
      const grip=e.target.closest?.('[data-youto-grip]');
      if(!grip||!e.isTrusted||!['ArrowUp','ArrowDown'].includes(e.key))return;
      e.preventDefault();e.stopImmediatePropagation();
      step(grip,e.key==='ArrowUp'?-1:1);
    });
    // Repaint only for row replacement, insertion or recycled links. Ignore
    // progress, image and style changes, including our own selection markers.
    if (typeof MutationObserver==='function') {
      const relevant=selector+',a[href*="watch"],[data-youto-playing]';
      const touchesRow=node=>node.nodeType===1 && (node.matches(relevant)||node.querySelector(relevant));
      observer=new MutationObserver(changes=>{
        if (!currentList() || frame!==null) return;
        const changed=changes.some(m=>m.type==='attributes' ?
          m.target.matches('a[href*="watch"]')||m.target.closest('[data-youto-row]') :
          Array.from(m.addedNodes).some(touchesRow)||Array.from(m.removedNodes).some(touchesRow));
        if(changed){
          if(drag&&(!drag.grip.isConnected||changes.some(m=>m.type==='attributes'&&drag.grip.parentElement?.contains(m.target))))finish(false);
          schedule();
        }
      });
      observer.observe(document.documentElement,{childList:true,subtree:true,attributes:true,attributeFilter:['href']});
    }
  }
  const wanted=Number(requested.searchParams.get('index'));
  queue.paint=(source,notify=false,moved=false)=>{
    const rows=source.slice().sort((a,b)=>a.slot-b.slot);
    if(!queue.isDragging())queue.rows=rows;
    // A video may occur more than once. Never guess another occurrence while
    // the requested row is still being fetched.
    const pos=rows.findIndex(row=>{
      if(!row.url)return false;
      const params=new URL(row.url).searchParams;
      return params.get('v')===current && (!(wanted>0)||Number(params.get('index'))===wanted);
    });
    const active=pos<0?null:rows[pos].node;
    document.querySelectorAll('[data-youto-playing]').forEach(node=>{
      if(node!==active)node.removeAttribute('data-youto-playing');
    });
    for(const {node,url,slot} of rows){
      if(!node.hasAttribute('data-youto-row'))node.setAttribute('data-youto-row','');
      let grip=node.querySelector(':scope > [data-youto-grip]');
      if(!url){
        if(grip)grip.remove();
        node.removeAttribute('data-youto-position');
        continue;
      }
      if(!grip){
        grip=document.createElement('button');
        grip.type='button';grip.setAttribute('data-youto-grip','');
        grip.setAttribute('aria-keyshortcuts','ArrowUp ArrowDown');
        node.appendChild(grip);
      }
      if(node.getAttribute('data-youto-position')!==String(slot))node.setAttribute('data-youto-position',String(slot));
      const label='Move song '+slot;
      if(grip.getAttribute('aria-label')!==label)grip.setAttribute('aria-label',label);
    }
    if(!queue.isDragging()&&(queue.order.size||moved)){
      // Keep the site's own DOM and continuation sentinel in source order.
      // Measure once per layout change, including variable-height rows.
      const boxes=source.map(r=>{
        const box=r.node.getBoundingClientRect();
        const top=box.top-(parseFloat(r.node.style.getPropertyValue('--youto-offset'))||0);
        r.top=top;r.height=box.height;
        return {top,bottom:top+box.height};
      });
      let top=boxes.length?boxes[0].top:0;
      for(let i=0;i<rows.length;i++){
        const r=rows[i],dy=top-r.top;
        if(Math.abs(dy)>.1){
          if(!r.node.hasAttribute('data-youto-offset'))r.node.setAttribute('data-youto-offset','');
          if(r.node.style.getPropertyValue('--youto-offset')!==dy+'px')r.node.style.setProperty('--youto-offset',dy+'px');
        }else{
          r.node.removeAttribute('data-youto-offset');r.node.style.removeProperty('--youto-offset');
        }
        if(i+1<rows.length)top+=r.height+boxes[i+1].top-boxes[i].bottom;
      }
      queue.watchSizes(queue.order.size?rows:[]);
    }
    if(active&&!active.hasAttribute('data-youto-playing'))active.setAttribute('data-youto-playing','');
    if(rows.length){
      const header=document.querySelector('yt-page-header-renderer,ytm-playlist-header-renderer');
      if(header&&!header.contains(rows[0].node)&&!header.hasAttribute('data-youto-queue-heading'))
        header.setAttribute('data-youto-queue-heading','');
    }
    const meta=document.querySelector('yt-page-header-renderer yt-content-metadata-view-model,ytm-playlist-header-renderer');
    const countMatch=meta && meta.textContent.match(/([0-9][0-9,]*)\s*(?:videos?|वीडियो|فيديو)/i);
    const total=countMatch?Number(countMatch[1].replace(/,/g,'')):0;
    function neighbor(step){
      const row=rows[pos+step];
      if(pos<0||!row||!row.url)return '';
      return row.slot===rows[pos].slot+step ? row.url : '';
    }
    // An old bookmark may already be at the end. Only read time badges on
    // the current and neighboring items. Titles and comments can contain times.
    const lengths={};
    if(pos>=0) for(const row of rows.slice(Math.max(0,pos-1),pos+2)){
      if(!row.url||Math.abs(row.slot-rows[pos].slot)>1)continue;
      const badge=row.node.querySelector('yt-thumbnail-badge-view-model .ytBadgeViewModelBadgeText,yt-thumbnail-badge-view-model,ytm-thumbnail-overlay-time-status-renderer,ytd-thumbnail-overlay-time-status-renderer,.ytThumbnailOverlayTimeStatusRendererHost,.ytBadgeViewModelBadgeText');
      const clock=badge && (badge.textContent||'').trim();
      if(!clock||!/^(?:\d{1,3}:[0-5]\d|\d{1,3}:[0-5]\d:[0-5]\d)$/.test(clock))continue;
      lengths[new URL(row.url).searchParams.get('v')]=clock.split(':').reduce((n,s)=>60*n+Number(s),0);
    }
    const titleNode=active?.querySelector('.ytLockupMetadataViewModelTitle, .media-item-headline, h3, h4');
    const channelNode=active?.querySelector('.ytContentMetadataViewModelMetadataRow .yt-core-attributed-string, .media-item-byline, ytm-badge-and-byline-renderer');
    const song=(titleNode?.textContent||'').trim().slice(0,220);
    const channel=(channelNode?.textContent||'').trim().slice(0,96);
    const result={song,channel,lengths,previous:neighbor(-1),next:neighbor(1),count:rows.length,total:total,position:pos<0?0:rows[pos].slot,
            name:document.title.replace(/\s*-\s*YouTube\s*$/i,'').trim(),scroll:Math.round(scrollY)};
    const signature=JSON.stringify([result.previous,result.next,result.position,result.count,total,lengths]);
    const changed=queue.signature!==signature;
    queue.signature=signature;
    if(notify&&(moved||changed))try{window.YoutoQueueEvents?.changed();}catch(_){}
    return result;
  };
  return queue.paint(collect());
})(__QUEUE_ADDRESS__)
