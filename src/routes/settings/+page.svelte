<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { LocalNotifications, type PermissionStatus } from '@capacitor/local-notifications';
	import { Button, IconButton, Snackbar, Switch } from 'material/svelte';
	import { Phm, syncWatchConfig } from '#lib/phm.js';
	import { getSettings, updateSettings, type SettingsRecord } from '#lib/stores.js';
	import { ICON_PATHS } from '#lib/icons.js';

	let settings = $state<SettingsRecord | null>(null);
	let notifStatus = $state<PermissionStatus | null>(null);
	let watchOn = $state(false);
	let snackbarOpen = $state(false);
	let snackbarMessage = $state('');

	function showSnack(message: string) {
		snackbarMessage = message;
		snackbarOpen = true;
	}

	async function refreshPermission(): Promise<void> {
		try {
			notifStatus = await LocalNotifications.checkPermissions();
		} catch (e) {
			console.warn('checkPermissions failed', e);
			notifStatus = null;
		}
	}

	async function requestPermission(): Promise<void> {
		try {
			const result = await LocalNotifications.requestPermissions();
			notifStatus = result;
			showSnack(
				result.display === 'granted'
					? 'Notifications allowed'
					: 'Notifications not granted'
			);
		} catch (e) {
			showSnack(`Permission request failed: ${e instanceof Error ? e.message : String(e)}`);
		}
	}

	async function writeSettings(patch: Partial<SettingsRecord>): Promise<void> {
		settings = await updateSettings(patch);
		await syncWatchConfig();
	}

	async function setWatch(enabled: boolean): Promise<void> {
		try {
			if (enabled) await syncWatchConfig();
			const result = await Phm.setWatchEnabled({ enabled });
			watchOn = result.enabled;
			if (!result.enabled && !enabled) watchOn = false;
			if (!result.enabled && enabled) {
				showSnack(`Watch not started: ${result.result ?? result.error ?? 'unknown'}`);
			}
		} catch (e) {
			console.warn('setWatchEnabled failed', e);
			watchOn = false;
		}
	}

	onMount(() => {
		(async () => {
			settings = await getSettings();
			await refreshPermission();
			try {
				const watchState = await Phm.getWatchState();
				watchOn = watchState.enabled;
			} catch (e) {
				console.warn('getWatchState failed', e);
			}
			// Reflect current foreground-watch state through the plugin result path:
			// enabling is idempotent in the service, disabling is covered by the toggle.
		})();
	});
</script>

<main>
	<header>
		<IconButton aria-label="Back to devices" onclick={() => goto('/')}>
			<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" focusable="false">
				<path d={ICON_PATHS.arrowBack} />
			</svg>
		</IconButton>
		<h1>Settings</h1>
	</header>

	<section aria-label="Notifications">
		<h2>Notifications</h2>
		<p class="subtle">
			Permission: {notifStatus ? notifStatus.display : 'unknown'}
		</p>
		<Button onclick={() => requestPermission()}>Request permission</Button>
		<div class="toggle-row">
			<span>Alert on join</span>
			<Switch
				checked={settings?.alertOnJoin ?? true}
				onchange={(e) => writeSettings({ alertOnJoin: (e.currentTarget as HTMLInputElement).checked })}
			/>
		</div>
		<div class="toggle-row">
			<span>Alert on unknown device</span>
			<Switch
				checked={settings?.alertOnUnknown ?? true}
				onchange={(e) => writeSettings({ alertOnUnknown: (e.currentTarget as HTMLInputElement).checked })}
			/>
		</div>
	</section>

	<section aria-label="Background watch">
		<h2>Background watch</h2>
		<div class="toggle-row">
			<span>Keep checking while the app is closed</span>
			<Switch
				checked={settings?.watchInBackground ?? true}
				onchange={(e) => writeSettings({ watchInBackground: (e.currentTarget as HTMLInputElement).checked })}
			/>
		</div>
		<p class="subtle">
			Keeps checking while the app is closed, with a persistent notification. Android may
			still kill it under battery optimisation; Doctor shows the measured state.
		</p>
		<div class="toggle-row">
			<span>Watch hotspot</span>
			<Switch checked={watchOn} onchange={(e) => setWatch((e.currentTarget as HTMLInputElement).checked)} />
		</div>
	</section>

	<Snackbar bind:open={snackbarOpen} message={snackbarMessage} />
</main>

<style>
	main {
		max-width: 720px;
		margin: 0 auto;
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 24px;
	}
	header {
		display: flex;
		align-items: center;
		gap: 8px;
	}
	h1 {
		font-size: 22px;
		font-weight: 500;
	}
	h2 {
		font-size: 16px;
		font-weight: 500;
		margin-bottom: 8px;
	}
	section {
		display: flex;
		flex-direction: column;
		gap: 12px;
		align-items: flex-start;
	}
	.toggle-row {
		display: flex;
		align-items: center;
		justify-content: space-between;
		width: 100%;
		max-width: 420px;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
</style>
