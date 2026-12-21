(() => {
  if (typeof window.__fastSetBrowserActive === 'function') return;

  const channel = 'fast-video-downloader:browser-media';
  let active = true;

  function pauseMedia(frame) {
    try {
      for (const media of frame.document.querySelectorAll('video, audio')) {
        if (!media.paused) media.pause();
      }
      for (let index = 0; index < frame.frames.length; index++) pauseMedia(frame.frames[index]);
    } catch {
      // Cross-origin frames receive the state through postMessage.
    }
  }

  function sendState(frame) {
    frame.postMessage({channel, active}, '*');
  }

  window.__fastSetBrowserActive = value => {
    if (typeof value !== 'boolean') return;
    active = value;
    if (!active) pauseMedia(window);
    for (let index = 0; index < window.frames.length; index++) sendState(window.frames[index]);
  };

  // Native hosts never expose their privileged interface to the Browse view.
  window.addEventListener('message', event => {
    if (event.data?.channel !== channel) return;
    if (window !== window.parent && event.source === window.parent && typeof event.data.active === 'boolean') {
      window.__fastSetBrowserActive(event.data.active);
    } else if (event.data.ready && event.source) {
      for (let index = 0; index < window.frames.length; index++) {
        if (window.frames[index] === event.source) sendState(event.source);
      }
    }
  });

  window.addEventListener('play', event => {
    if (!active && event.target instanceof HTMLMediaElement) event.target.pause();
  }, true);

  if (window !== window.parent) window.parent.postMessage({channel, ready: true}, '*');
})();
