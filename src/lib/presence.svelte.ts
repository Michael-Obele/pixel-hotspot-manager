/**
 * Tiny shared UI presence state (runes module):
 * - fingerprints of clients seen in the latest foreground merge cycle
 *   (drives the History unknown-count nav badge in the root layout);
 * - refresh signal counter incremented by the app-bar refresh action,
 *   observed by the Home page effect.
 */
export const presence = $state<{ fingerprints: string[] }>({ fingerprints: [] });

export function setPresence(fingerprints: string[]): void {
	presence.fingerprints = fingerprints;
}

export const refreshSignal = $state({ count: 0 });

export function requestRefresh(): void {
	refreshSignal.count += 1;
}
