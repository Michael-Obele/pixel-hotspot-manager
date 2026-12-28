import {
	argbFromHex,
	hexFromArgb,
	Hct,
	SchemeTonalSpot
} from '@material/material-color-utilities';
import { getSettings, type SettingsRecord } from './stores.js';

/**
 * Material 3 token generation from the settings seed colour.
 * Tokens are emitted as overrides of the `--mtrl-sys-color-*` custom
 * properties published by `material/styles/base` (imported once in the root
 * layout), for the currently effective light/dark scheme.
 */

const ROLES = [
	'primary',
	'onPrimary',
	'primaryContainer',
	'onPrimaryContainer',
	'secondary',
	'onSecondary',
	'secondaryContainer',
	'onSecondaryContainer',
	'tertiary',
	'onTertiary',
	'tertiaryContainer',
	'onTertiaryContainer',
	'surface',
	'onSurface',
	'surfaceVariant',
	'onSurfaceVariant',
	'surfaceDim',
	'surfaceBright',
	'surfaceContainerLowest',
	'surfaceContainerLow',
	'surfaceContainer',
	'surfaceContainerHigh',
	'surfaceContainerHighest',
	'outline',
	'outlineVariant',
	'error',
	'onError',
	'errorContainer',
	'onErrorContainer'
] as const;

function kebab(role: string): string {
	return role.replace(/([a-z0-9])([A-Z])/g, '$1-$2').toLowerCase();
}

export function effectiveDark(mode: SettingsRecord['themeMode']): boolean {
	if (mode === 'dark') return true;
	if (mode === 'light') return false;
	return globalThis.matchMedia?.('(prefers-color-scheme: dark)').matches ?? false;
}

export function applyTheme(mode: SettingsRecord['themeMode'], seedColor: string): void {
	if (typeof document === 'undefined') return;
	const dark = effectiveDark(mode);
	let argb: number;
	try {
		argb = argbFromHex(seedColor);
	} catch {
		argb = argbFromHex('#f59e0b');
	}
	const scheme = new SchemeTonalSpot(Hct.fromInt(argb), dark, 0);
	const lines: string[] = [];
	for (const role of ROLES) {
		const color = scheme.colors[role]();
		lines.push(`--mtrl-sys-color-${kebab(role)}: ${hexFromArgb(color.getArgb(scheme))};`);
	}
	let style = document.getElementById('phm-theme') as HTMLStyleElement | null;
	if (!style) {
		style = document.createElement('style');
		style.id = 'phm-theme';
		document.head.appendChild(style);
	}
	style.textContent = `:root{${lines.join('')}}`;
	document.documentElement.style.colorScheme = dark ? 'dark' : 'light';
}

/**
 * Reads settings once, applies the theme, and re-applies when the system
 * colour scheme flips while in system mode. Returns a cleanup function.
 */
export async function initTheme(): Promise<() => void> {
	const settings = await getSettings();
	applyTheme(settings.themeMode, settings.seedColor);
	if (settings.themeMode !== 'system') return () => {};
	const mq = globalThis.matchMedia?.('(prefers-color-scheme: dark)');
	if (!mq) return () => {};
	const onChange = () => applyTheme('system', settings.seedColor);
	mq.addEventListener('change', onChange);
	return () => mq.removeEventListener('change', onChange);
}
