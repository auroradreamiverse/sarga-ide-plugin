(() => {
    const root = document.querySelector<HTMLElement>("[data-storyboard-player]");
    const toggle = root?.querySelector<HTMLButtonElement>("[data-play]");
    const seek = root?.querySelector<HTMLInputElement>("[data-seek]");
    const clock = root?.querySelector<HTMLOutputElement>("[data-timecode]");
    const status = root?.querySelector<HTMLElement>("[data-status]");
    if (!root?.dataset.storyboardPlayer || !toggle || !seek || !clock || !status) return;

    const model = JSON.parse(root.dataset.storyboardPlayer) as SargaStoryboardPlayer.Model;
    const api = acquireVsCodeApi();
    const savedPosition = api.getState()?.position;
    const timecode = (seconds: number): string => {
        const total = Math.round(Math.abs(seconds) * 1000);
        const pieces = [Math.floor(total / 3600000), Math.floor(total / 60000) % 60, Math.floor(total / 1000) % 60];
        const time = pieces.map(value => String(value).padStart(2, "0")).join(":");
        return `${seconds < 0 ? "-" : ""}${time}.${String(total % 1000).padStart(3, "0")}`;
    };
    const running = (active: boolean) => {
        toggle.textContent = active ? "Pause" : "Play";
    };

    if (model.mode === "media") {
        const media = root.querySelector<HTMLMediaElement>("video, audio");
        if (!media) return;
        const update = () => {
            seek.value = String(media.currentTime);
            clock.value = timecode(media.currentTime);
            api.setState({ position: media.currentTime });
        };
        const loadDuration = () => {
            const duration = media.duration;
            if (!Number.isFinite(duration) || duration <= 0) return;
            seek.max = String(duration);
            seek.disabled = false;
            if (savedPosition !== undefined && savedPosition >= 0 && savedPosition < duration) {
                media.currentTime = savedPosition;
            }
            update();
        };
        media.addEventListener("loadedmetadata", loadDuration);
        if (media.readyState >= HTMLMediaElement.HAVE_METADATA) loadDuration();
        media.addEventListener("timeupdate", update);
        media.addEventListener("play", () => running(true));
        media.addEventListener("pause", () => running(false));
        media.addEventListener("ended", () => running(false));
        media.addEventListener("error", () => { status.textContent = "The saved media could not be played."; });
        seek.addEventListener("input", () => {
            if (Number.isFinite(media.duration)) media.currentTime = Number(seek.value);
            update();
        });
        toggle.addEventListener("click", () => {
            if (media.paused) {
                void media.play().catch(() => { status.textContent = "The saved media could not be played."; });
            } else {
                media.pause();
            }
        });
        return;
    }

    const timeline = model.timeline;
    const image = root.querySelector<HTMLImageElement>("[data-frame]");
    if (!timeline || !image) return;
    let frame = savedPosition !== undefined && Number.isInteger(savedPosition) &&
        timeline.start <= savedPosition && savedPosition < timeline.endExclusive ? savedPosition : timeline.start;
    let requested = 0;
    let pending = false;
    let playing = false;
    let anchorTime = 0;
    let anchorFrame = 0;
    let animation: number | undefined;

    const display = (value: number) => {
        frame = value;
        seek.value = String(frame);
        clock.value = `${timecode(frame * timeline.secondsPerFrame)} · frame ${frame}`;
        api.setState({ position: frame });
        const request = ++requested;
        image.hidden = true;
        image.removeAttribute("src");
        if (!timeline.available.some(range => range.start <= frame && frame < range.endExclusive)) {
            status.textContent = `Frame ${frame} is unavailable.`;
            pending = false;
            return;
        }
        pending = true;
        status.textContent = `Loading frame ${frame}…`;
        api.postMessage({ type: "storyboard.frame.open", request, frame });
    };
    const advance = (now: number) => {
        animation = undefined;
        if (!playing) return;
        const next = anchorFrame + Math.floor((now - anchorTime) / (1000 * timeline.secondsPerFrame));
        const last = timeline.endExclusive - 1;
        if (!pending && Math.min(next, last) > frame) display(Math.min(next, last));
        if (next >= timeline.endExclusive && frame === last && !pending) {
            playing = false;
            running(false);
            return;
        }
        animation = requestAnimationFrame(advance);
    };
    window.addEventListener("message", (event: MessageEvent<SargaStoryboardPlayer.FrameResult>) => {
        const reply = event.data;
        if (reply?.type !== "storyboard.frame.result" || reply.request !== requested || reply.frame !== frame) return;
        pending = false;
        if (reply.uri) {
            image.src = reply.uri;
            image.alt = `Frame ${frame}`;
            image.hidden = false;
        }
        status.textContent = reply.message ?? "";
    });
    image.addEventListener("error", () => {
        image.hidden = true;
        status.textContent = `The saved image for frame ${frame} could not be displayed.`;
    });
    seek.min = String(timeline.start);
    seek.max = String(timeline.endExclusive - 1);
    seek.step = "1";
    seek.disabled = false;
    seek.addEventListener("input", () => {
        const value = Number(seek.value);
        if (!Number.isInteger(value) || value < timeline.start || value >= timeline.endExclusive) return;
        display(value);
        anchorTime = performance.now();
        anchorFrame = frame;
    });
    toggle.addEventListener("click", () => {
        playing = !playing;
        running(playing);
        if (!playing) {
            if (animation !== undefined) cancelAnimationFrame(animation);
            animation = undefined;
            return;
        }
        if (frame === timeline.endExclusive - 1) display(timeline.start);
        anchorTime = performance.now();
        anchorFrame = frame;
        animation = requestAnimationFrame(advance);
    });
    display(frame);
})();
