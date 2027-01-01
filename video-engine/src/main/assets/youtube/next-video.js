(function(current){
  var page;try{page=new URL(location.href);}catch(_){return '';}
  // Do not scan a stale watch document while the next navigation is loading.
  if(page.searchParams.get('v')!==current)return '';
  var expected=new URL(__WATCH_ADDRESS__),playlist=expected.searchParams.get('list');
  if(playlist&&!/^RD/i.test(playlist)){
    if(page.searchParams.get('list')!==playlist)return '';
    var rows=document.querySelectorAll('ytm-playlist-panel-video-renderer,ytd-playlist-panel-video-renderer');
    function item(row){
      var anchor=row&&row.querySelector('a[href*="watch"]');
      if(!anchor)return null;
      try{
        var u=new URL(anchor.href,location.href),list=u.searchParams.get('list');
        if(u.protocol!=='https:'||!(u.hostname==='youtube.com'||u.hostname.endsWith('.youtube.com'))||
            u.pathname!=='/watch'||(list&&list!==playlist)||!/^[-_a-zA-Z0-9]{11}$/.test(u.searchParams.get('v')))return null;
        return u;
      }catch(_){return null;}
    }
    var selected=-1,index=Number(expected.searchParams.get('index'));
    for(var r=0;r<rows.length;r++){
      var here=item(rows[r]);
      if(!here||here.searchParams.get('v')!==current)continue;
      if(index>0&&here.searchParams.has('index')&&Number(here.searchParams.get('index'))!==index)continue;
      if(selected<0)selected=r;
      if(rows[r].getAttribute('selected')!==null&&rows[r].getAttribute('selected')!=='false'||rows[r].getAttribute('aria-current')==='true'){selected=r;break;}
    }
    if(selected<0)return '';
    var following=item(rows[selected+1]);
    if(!following||following.searchParams.get('v')===current)return '';
    var prior=index||Number(item(rows[selected]).searchParams.get('index'));
    if(prior&&following.searchParams.has('index')&&Number(following.searchParams.get('index'))!==prior+1)return '';
    following.searchParams.set('list',playlist);
    if(prior)following.searchParams.set('index',String(prior+1));
    return following.href;
  }
  function address(value){try{
    var u=new URL(value,location.href),id=u.searchParams.get('v');
    if(u.protocol!=='https:'||!(u.hostname==='youtube.com'||u.hostname.endsWith('.youtube.com'))||u.pathname!=='/watch'||!id||! /^[A-Za-z0-9_-]{11}$/.test(id)||id===current)return '';
    u.searchParams.delete('list');u.searchParams.delete('index');
    return u.href;
  }catch(_){return '';}}
  var selectors=['ytm-compact-autoplay-renderer a[href]','ytd-compact-video-renderer a[href]','ytm-video-with-context-renderer a[href]','ytm-compact-video-renderer a[href]','ytm-watch-next-secondary-results-renderer yt-lockup-view-model a[href]','ytm-item-section-renderer yt-lockup-view-model a[href*="/watch?"]','ytm-watch-next-secondary-results-renderer a[href*="/watch?"]'];
  for(var s=0;s<selectors.length;s++){
    var links=document.querySelectorAll(selectors[s]);for(var i=0;i<links.length;i++){if(links[i].closest('ytm-promoted-video-renderer,ytm-ad-slot-renderer,ytd-ad-slot-renderer,ytm-reel-shelf-renderer,ytm-playlist-panel-renderer,ytd-playlist-panel-renderer'))continue;var next=address(links[i].href);if(next)return next;}
  }
  // Feed cards can store their watch link in renderer data rather than an anchor.
  var visited=new Set(),nodes=0;
  function recommendation(value,depth){
    if(!value||typeof value!=='object'||depth>24||visited.has(value)||++nodes>12000)return '';
    visited.add(value);
    var ep=value.watchEndpoint;
    if(ep&&typeof ep.videoId==='string'){
      var found=address('/watch?v='+encodeURIComponent(ep.videoId));if(found)return found;
    }
    var keys=Object.keys(value);for(var k=0;k<keys.length;k++){
      if(/adSlot|adPlacement|promoted|tracking|playlist|mix/i.test(keys[k]))continue;
      var found=recommendation(value[keys[k]],depth+1);if(found)return found;
    }return '';
  }
  var app=document.querySelector('ytm-app');
  return recommendation(app&&app.data,0)||recommendation(window.ytInitialData,0)||'';
})(__CURRENT_VIDEO__)
