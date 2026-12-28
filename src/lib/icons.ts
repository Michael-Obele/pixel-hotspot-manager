/**
 * Inline SVG icon paths (24px viewBox, Material-style, hand-authored).
 * Render with explicit width/height + fill="currentColor" so IconButton
 * shadow DOM shows them (the M3a gate found a bare <svg> invisible).
 */
export const ICON_PATHS = {
	refresh: 'M17.65 6.35A8 8 0 1 0 19.73 14h-2.08a6 6 0 1 1-1.41-6.24L13 11h7V4z',
	arrowBack: 'M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20z',
	info: 'M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20zm1 15h-2v-6h2zm0-8h-2V7h2z',
	copy: 'M16 1H4a2 2 0 0 0-2 2v14h2V3h12zm3 4H8a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2V7a2 2 0 0 0-2-2zm0 16H8V7h11z',
	shield: 'M12 2l8 3v6c0 5-3.4 9.4-8 11-4.6-1.6-8-6-8-11V5z',
	check: 'M9 16.17L4.83 12l-1.42 1.41L9 19 21 7l-1.41-1.41z',
	history:
		'M13 3a9 9 0 1 0 9 9h-2a7 7 0 1 1-7-7 7 7 0 0 1 7 7h3a9 9 0 0 0-10-9zm1 5h-2v6l5.2 3.12 1-1.64L14 11z',
	settings:
		'M19.14 12.94a7.07 7.07 0 0 0 0-1.88l2.03-1.58a.49.49 0 0 0 .12-.61l-1.92-3.32a.49.49 0 0 0-.61-.22l-2.39.96a7.01 7.01 0 0 0-1.62-.94l-.36-2.54a.48.48 0 0 0-.47-.42h-3.84a.48.48 0 0 0-.47.42l-.36 2.54a7.01 7.01 0 0 0-1.62.94l-2.39-.96a.49.49 0 0 0-.61.22L2.78 9.87a.49.49 0 0 0 .12.61l2.03 1.58a7.07 7.07 0 0 0 0 1.88l-2.03 1.58a.49.49 0 0 0-.12.61l1.92 3.32c.14.24.42.34.61.22l2.39-.96c.49.4 1.03.72 1.62.94l.36 2.54c.05.24.24.42.47.42h3.84c.24 0 .44-.18.47-.42l.36-2.54a7.01 7.01 0 0 0 1.62-.94l2.39.96c.2.12.47.02.61-.22l1.92-3.32a.49.49 0 0 0-.12-.61zM12 15.6A3.6 3.6 0 1 1 12 8.4a3.6 3.6 0 0 1 0 7.2z',
	home: 'M10 20v-6h4v6h5v-8h3L12 3 2 12h3v8z'
} as const;

export type IconName = keyof typeof ICON_PATHS;

/** Full inline SVG markup for components that take icon markup (NavigationBarItem). */
export function iconSvg(name: IconName): string {
	return `<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="${ICON_PATHS[name]}"/></svg>`;
}
