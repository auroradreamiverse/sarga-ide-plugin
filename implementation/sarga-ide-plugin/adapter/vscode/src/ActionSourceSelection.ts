import type { ActionSource } from "./ActionContextProtocol";

export function isCurrentActionSource(captured: ActionSource | undefined, current: ActionSource | undefined): boolean {
    return !captured || !!current && captured.uri === current.uri && captured.version === current.version &&
        captured.range.start === current.range.start && captured.range.end === current.range.end;
}
