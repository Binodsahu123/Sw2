// Keep the site's click handler, history, login checks and single-page navigation intact.
(function () {
    if (window.__youtoPivots || window.top !== window || location.protocol !== 'https:' ||
        !/^(?:m\.|www\.)?youtube\.com$/.test(location.hostname) || location.port ||
        typeof document.startViewTransition !== 'function') return;
    window.__youtoPivots = true;

    function section(path) {
        switch (path.replace(/\/$/, '')) {
            case '': return 'home';
            case '/feed/subscriptions': return 'subscriptions';
            case '/feed/you': case '/feed/library': return 'you';
            default: return '';
        }
    }

    function destination(item) {
        const link = item.closest('a[href]') || item.querySelector('a[href]');
        if (link) {
            const url = new URL(link.href, location.href);
            if (url.origin !== location.origin || url.username || url.password) return '';
            return section(url.pathname);
        }
        // Mobile buttons sometimes expose just an icon and a label, with no href.
        const bar = item.closest('ytm-pivot-bar-renderer,ytm-mobile-bottom-bar-renderer,.pivot-bar-renderer');
        if (!bar) return '';
        const items = bar.querySelectorAll('ytm-pivot-bar-item-renderer');
        const all = items.length ? items : bar.querySelectorAll('.pivot-bar-item-tab');
        if (all.length !== 4) return '';
        const index = Array.from(all).findIndex(tab => tab === item || tab.contains(item) || item.contains(tab));
        return ['home', '', 'subscriptions', 'you'][index] || '';
    }

    // Pause the two root images by selector. Some WebViews expose their animations
    // without a pseudoElement name, so matching Animation.effect alone is unreliable.
    const style = document.createElement('style');
    style.textContent =
        ':root[data-youto-route]::view-transition-old(root),:root[data-youto-route]::view-transition-new(root){animation-duration:145ms!important;}' +
        ':root[data-youto-route="waiting"]::view-transition-old(root),:root[data-youto-route="waiting"]::view-transition-new(root){animation-play-state:paused!important;}';
    (document.head || document.documentElement).appendChild(style);
    const root = document.documentElement;
    let transition, timer;
    function cleanup() {
        clearTimeout(timer);
        root.removeAttribute('data-youto-route');
        transition = null;
    }
    function release() {
        const previous = transition;
        cleanup();
        if (previous) previous.skipTransition();
    }
    window.addEventListener('pagehide', release);
    window.addEventListener('popstate', release);
    window.addEventListener('pointerdown', () => { if (transition) release(); }, true);
    document.addEventListener('click', function (event) {
        if (!event.isTrusted || event.defaultPrevented || event.button !== 0 ||
            !event.target.closest || document.hidden || document.fullscreenElement ||
            matchMedia('(prefers-reduced-motion: reduce)').matches) return;
        const pivot = event.target.closest('ytm-pivot-bar-item-renderer,.pivot-bar-item-tab');
        if (!pivot) return;
        release();
        const from = section(location.pathname), to = destination(pivot);
        if (!from || !to || from === to) return;
        // The site can defer its render until the next animation frame. Avoid freezing
        // the document while it fetches or lays out the list. Hold just the visual
        // transition for a bounded time while the new page continues rendering.
        const until = performance.now() + 680;
        function visibleImage(img) {
            if (!img.complete || img.naturalWidth < 75) return false;
            const r = img.getBoundingClientRect();
            return r.width >= 75 && r.height >= 40 && r.bottom > 55 && r.top < innerHeight - 52 &&
                r.right > 0 && r.left < innerWidth && (!img.checkVisibility || img.checkVisibility());
        }
        const original = new Set(Array.from(document.images).filter(visibleImage).map(i => i.currentSrc));
        try {
            root.setAttribute('data-youto-route', 'waiting');
            const current = document.startViewTransition(() => new Promise(resolve => {
                // Let the site apply its first synchronous routing change before releasing
                // the compositor. Delayed thumbnails are handled by the image-pair style.
                setTimeout(resolve, 65);
            }));
            transition = current;
            const finish = () => { if (transition === current) cleanup(); };
            const resume = () => {
                if (transition !== current) return;
                root.setAttribute('data-youto-route','fading');
                clearTimeout(timer);
                timer = setTimeout(() => { if (transition === current) release(); }, 350);
            };
            timer = setTimeout(resume, Math.max(0, until - performance.now()));
            current.finished.then(finish,finish);
            current.ready.then(function check() {
                if (transition !== current || root.getAttribute('data-youto-route') !== 'waiting') return;
                const path = section(location.pathname);
                if (!path || performance.now() >= until || document.hidden ||
                    Array.from(document.querySelectorAll('dialog[open],[role=dialog][aria-modal=true]')).some(el =>
                        el.offsetWidth && el.offsetHeight && (!el.checkVisibility || el.checkVisibility())) ||
                    (path === to && Array.from(document.images).some(img =>
                        !original.has(img.currentSrc) && visibleImage(img)))) {
                    resume();
                } else setTimeout(check,32);
            }).catch(finish);
        } catch (ignored) { cleanup(); }
    }, true);
})();
