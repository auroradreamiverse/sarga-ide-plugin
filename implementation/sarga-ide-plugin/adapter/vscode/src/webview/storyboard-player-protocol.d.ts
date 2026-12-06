declare namespace SargaStoryboardPlayer {
    interface Timeline {
        readonly start: number;
        readonly endExclusive: number;
        readonly secondsPerFrame: number;
        readonly available: readonly { readonly start: number; readonly endExclusive: number }[];
    }

    interface Model {
        readonly mode: "media" | "frames";
        readonly timeline?: Timeline;
    }

    interface OpenFrame {
        readonly type: "storyboard.frame.open";
        readonly request: number;
        readonly frame: number;
    }

    interface FrameResult {
        readonly type: "storyboard.frame.result";
        readonly request: number;
        readonly frame: number;
        readonly uri?: string;
        readonly message?: string;
    }

    interface WebviewApi {
        postMessage(message: OpenFrame): void;
        getState(): { readonly position: number } | undefined;
        setState(state: { readonly position: number }): void;
    }
}

declare function acquireVsCodeApi(): SargaStoryboardPlayer.WebviewApi;
