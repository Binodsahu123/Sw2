(function () {
  if (window === window.parent || !location.pathname.startsWith('/embed/')) return;
  const allowed = ['auto', 'tiny', 'small', 'medium', 'large', 'hd720', 'hd1080', 'hd1440', 'hd2160'];
  // Start captions off for each newly loaded video. The CC button can turn
  // them on for the current video without saving that choice as a default.
  let captionsOff = true;
  let captionsVideo = '';
  function keepCaptionsOff() {
    const player = document.getElementById('movie_player');
    if (!player) return;
    try {
      const video = player.getVideoData && player.getVideoData().video_id;
      if (video && video !== captionsVideo) { captionsVideo = video; captionsOff = true; }
      if (!captionsOff) return;
      player.setOption('captions', 'track', {});
      player.unloadModule('captions');
    } catch (_) {}
  }
  ['seeking', 'seeked', 'playing', 'loadedmetadata'].forEach(name =>
    document.addEventListener(name, keepCaptionsOff, true));
  // The captions module may load after the media event during a seek.
  setInterval(function () {
    if (!captionsOff) return;
    const player = document.getElementById('movie_player');
    try {
      const track = player && player.getOption('captions', 'track');
      if (track && Object.keys(track).length) keepCaptionsOff();
    } catch (_) {}
  }, 500);
  const wait = ms => new Promise(resolve => setTimeout(resolve, ms));
  window.addEventListener('message', async function (event) {
    if (event.source !== window.parent || event.origin !== __YOUTO_PARENT_ORIGIN__) return;
    let command;
    try { command = typeof event.data === 'string' ? JSON.parse(event.data) : event.data; } catch (_) { return; }
    if (!command || command.type !== 'youto-settings' || !Number.isInteger(command.request)) return;
    const player = document.getElementById('movie_player');
    const reply = {request: command.request, video: command.video, success: false};
    let captionsEnabled = false;
    try { const track = player && player.getOption('captions', 'track'); captionsEnabled = !!(track && Object.keys(track).length); } catch (_) {}
    try {
      if (!player || !player.getVideoData || player.getVideoData().video_id !== command.video) throw Error('Video is still loading. Try again shortly.');
      if (command.op === 'qa-chrome' && typeof window.__youtoInspectEmbed === 'function') {
        Object.assign(reply, window.__youtoInspectEmbed(), {success:true});
        if (window.YoutoFrameSettings) window.YoutoFrameSettings.postMessage(JSON.stringify(reply));
        return;
      }
      if (command.op === 'dimensions') {
        // Read only intrinsic media geometry. Never zoom or crop the embed,
        // change the video element, or carry an advert's dimensions into a track.
        const media = player.querySelector('video');
        if (!media || media.readyState < 1 || player.classList.contains('ad-showing') ||
            !Number.isInteger(media.videoWidth) || !Number.isInteger(media.videoHeight) ||
            media.videoWidth < 1 || media.videoHeight < 1) throw Error('Video size is not available.');
        reply.width = media.videoWidth;
        reply.height = media.videoHeight;
        reply.success = true;
        if (window.YoutoFrameSettings) window.YoutoFrameSettings.postMessage(JSON.stringify(reply));
        return;
      }
      if (command.op === 'quality') {
        if (!allowed.includes(command.value)) throw Error('Quality is unavailable.');
        if (typeof player.setPlaybackQualityRange !== 'function') throw Error('Quality selection is unavailable in this player.');
        try {
          if (window.localStorage) {
            if (command.value === 'auto') localStorage.removeItem('yt-player-quality');
            else {
              const now = Date.now();
              localStorage.setItem('yt-player-quality', JSON.stringify({data: command.value, creation: now, expiration: now + 2419200000}));
            }
          }
        } catch (_) { /* A blocked preference store must not prevent the current quality change. */ }
        player.setPlaybackQualityRange(command.value, command.value);
        for (let attempt = 0; attempt < 12 && command.value !== 'auto' && player.getPlaybackQuality() !== command.value; attempt++) {
          await wait(250);
          if (player.getVideoData().video_id !== command.video) throw Error('The video changed.');
        }
        if (command.value !== 'auto' && player.getPlaybackQuality() !== command.value) throw Error('YouTube has not applied this quality. Try another resolution.');
      } else if (command.op === 'audio-list' || command.op === 'audio-set') {
        if (typeof player.getAvailableAudioTracks !== 'function' || typeof player.getAudioTrack !== 'function' ||
            typeof player.setAudioTrack !== 'function') throw Error('Audio selection is unavailable in this player.');
        // Read language metadata by shape, since the wrapper key varies between player versions.
        function info(track) {
          if (!track) return null;
          return Object.values(track).find(v => v && typeof v === 'object' && typeof v.name === 'string'
            && typeof v.id === 'string' && ('isDefault' in v || 'isAutoDubbed' in v)) || null;
        }
        const key = t => (info(t) || {}).id || (t && t.id) || '';
        const check = () => { if (player.getVideoData().video_id !== command.video) throw Error('The video changed.'); };
        let tracks = player.getAvailableAudioTracks() || [];
        for (let n=0; n<5 && !tracks.length; n++) {
          await wait(250); check(); tracks = player.getAvailableAudioTracks() || [];
        }
        const choices = new Map();
        for (const t of tracks) if (key(t) && !choices.has(key(t))) choices.set(key(t),t);
        if (command.op === 'audio-set') {
          const selected = choices.get(command.value);
          if (!selected) throw Error('This track is no longer available.');
          if (key(player.getAudioTrack()) !== command.value) player.setAudioTrack(selected);
          for (let n=0; n<12 && key(player.getAudioTrack()) !== command.value; n++) { await wait(200); check(); }
          if (key(player.getAudioTrack()) !== command.value) throw Error('Audio did not switch. Try again.');
        }
        reply.audioTracks = Array.from(choices, ([id,t],i) => {
          const meta = info(t) || {};
          let name = meta.name || t.displayName || ('Track ' + (i+1));
          if (meta.isAutoDubbed && !/auto.dub/i.test(name)) name += ' · Auto-dubbed';
          return {id,name};
        });
        reply.activeAudio = key(player.getAudioTrack());
      } else if (command.op === 'captions-list') {
        player.loadModule('captions');
        let tracks = [];
        for (let attempt = 0; attempt < 8 && !tracks.length; attempt++) {
          await wait(400);
          if (player.getVideoData().video_id !== command.video) throw Error('The video changed.');
          tracks = player.getOption('captions', 'tracklist') || [];
        }
        reply.captionTracks = tracks.map(track => ({
          languageCode: track.languageCode || '',
          languageName: track.languageName || track.displayName || track.languageCode || 'Caption',
          kind: track.kind || ''
        })).filter(track => track.languageCode);
      } else if (command.op === 'captions') {
        if (command.value === 'off') {
          captionsOff = true;
          keepCaptionsOff();
          captionsEnabled = false;
        }
        else if (command.value === 'on' || command.value.startsWith('language:')) {
          captionsOff = false;
          captionsVideo = command.video;
          player.loadModule('captions');
          await wait(500);
          if (player.getVideoData().video_id !== command.video) throw Error('The video changed.');
          const tracks = player.getOption('captions', 'tracklist') || [];
          if (!tracks.length) throw Error('Captions are unavailable for this video.');
          const selection = command.value.startsWith('language:') ? command.value.substring(9).split('|') : [];
          const code = selection[0] || '';
          const kind = selection[1] || '';
          const selected = code ? tracks.find(track => track.languageCode === code && (!kind || (track.kind || '') === kind)) : tracks[0];
          if (!selected) throw Error('That caption language is unavailable.');
          player.setOption('captions', 'track', selected);
          captionsEnabled = true;
        } else throw Error('Invalid captions setting.');
      } else if (command.op !== 'read') throw Error('Invalid setting.');
      reply.qualities = player.getAvailableQualityLevels().filter(value => allowed.includes(value));
      reply.actual = player.getPlaybackQuality();
      reply.title = (player.getVideoData() && player.getVideoData().title) || '';
      reply.captionsEnabled = captionsEnabled;
      reply.success = true;
    } catch (error) { reply.error = error.message || 'Could not change this setting.'; }
    if (window.YoutoFrameSettings) window.YoutoFrameSettings.postMessage(JSON.stringify(reply));
  });
})();
