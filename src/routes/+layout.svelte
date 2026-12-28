<script lang="ts">
	import 'material/styles/base';
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import { Button, IconButton, NavigationBar, NavigationBarItem, TopAppBar } from 'material/svelte';
	import Scaffold from 'material/svelte/scaffold';
	import favicon from '#lib/assets/favicon.svg';
	import { initTheme } from '#lib/theme.js';
	import { getSettings, liveDevices, updateSettings, type DeviceRecord } from '#lib/stores.js';
	import { PhmValidated } from '#lib/phm.js';
	import { ICON_PATHS, iconSvg } from '#lib/icons.js';
	import { presence, requestRefresh } from '#lib/presence.svelte.js';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	let showOnboarding = $state(false);
	let waitingForGrant = $state(false);

	const pathname = $derived(page.url.pathname);
	const isHome = $derived(pathname === '/');
	const isSubroute = $derived(pathname !== '/');
	const title = $derived(
		pathname.startsWith('/device/')
			? 'Device'
			: pathname === '/history'
				? 'History'
				: pathname === '/doctor'
					? 'Doctor'
					: pathname === '/settings'
						? 'Settings'
						: 'Pixel Hotspot Manager'
	);
	// Detail is reached from Home (or History): Home stays the active tab there.
	const activeTab = $derived(
		pathname === '/history'
			? 'history'
			: pathname === '/doctor'
				? 'doctor'
				: pathname === '/settings'
					? 'settings'
					: 'home'
	);

	const live = liveDevices();
	const unknownConnectedCount = $derived.by(() => {
		const present = new Set(presence.fingerprints.map((f) => f.toLowerCase()));
		const devices = (live.current ?? []) as unknown as DeviceRecord[];
		return devices.filter((d) => !d.known && present.has(d.fingerprint.toLowerCase())).length;
	});

	function goBack(): void {
		if (window.history.length > 1) {
			window.history.back();
		} else {
			void goto('/');
		}
	}

	async function finishOnboarding(): Promise<void> {
		await updateSettings({ onboardingDone: true });
		showOnboarding = false;
		waitingForGrant = false;
	}

	async function continueOnboarding(): Promise<void> {
		if (waitingForGrant) return;
		const caps = await PhmValidated.getCapabilities();
		if (caps.shizukuGranted || caps.degradedReason === 'shizuku_not_running') {
			await finishOnboarding();
			return;
		}
		if (caps.degradedReason === 'permission_required') {
			waitingForGrant = true;
			// Poll until the grant lands (or the user uses Skip — always available).
			const poll = async () => {
				while (waitingForGrant) {
					await new Promise((r) => setTimeout(r, 2000));
					if (!waitingForGrant) return;
					const next = await PhmValidated.getCapabilities();
					if (next.shizukuGranted) {
						await finishOnboarding();
						return;
					}
					if (next.degradedReason !== 'permission_required') {
						await finishOnboarding();
						return;
					}
				}
			};
			void poll();
			return;
		}
		// Any other degraded state: proceed rather than loop.
		await finishOnboarding();
	}

	onMount(() => {
		let cleanupTheme: (() => void) | undefined;
		let cancelled = false;
		initTheme()
			.then((stop) => {
				if (cancelled) stop();
				else cleanupTheme = stop;
			})
			.catch((e: unknown) => {
				console.warn('theme init failed', e);
			});
		(async () => {
			try {
				const settings = await getSettings();
				if (!cancelled && !settings.onboardingDone) showOnboarding = true;
			} catch (e) {
				console.warn('settings load failed', e);
			}
		})();
		return () => {
			cancelled = true;
			waitingForGrant = false;
			cleanupTheme?.();
		};
	});
</script>

<svelte:head>
	<link rel="icon" href={favicon} />
</svelte:head>

<div class="shell">
	<Scaffold layout="single-pane">
		{#snippet top()}
			{#if !showOnboarding}
				<TopAppBar headline={title} style="--mtrl-top-app-bar-position: relative">
					{#snippet leading()}
						{#if isSubroute}
							<IconButton aria-label="Back" onclick={() => goBack()}>
								<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" focusable="false">
									<path d={ICON_PATHS.arrowBack} />
								</svg>
							</IconButton>
						{:else}
							<img src={favicon} alt="" width="28" height="28" style="display:block" />
						{/if}
					{/snippet}
					{#snippet trailing()}
						{#if isHome}
							<IconButton aria-label="Refresh devices" onclick={() => requestRefresh()}>
								<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" focusable="false">
									<path d={ICON_PATHS.refresh} />
								</svg>
							</IconButton>
						{/if}
					{/snippet}
				</TopAppBar>
			{/if}
		{/snippet}
		{#snippet bottom()}
			{#if !showOnboarding}
				<NavigationBar value={activeTab} ariaLabel="Primary navigation">
					<NavigationBarItem value="home" href="/" icon={iconSvg('home')}>Home</NavigationBarItem>
					<NavigationBarItem
						value="history"
						href="/history"
						icon={iconSvg('history')}
						badge={unknownConnectedCount > 0 ? String(unknownConnectedCount) : undefined}
						badgeLabel={unknownConnectedCount > 0
							? `${unknownConnectedCount} unknown device${unknownConnectedCount === 1 ? '' : 's'} connected`
							: undefined}
					>
						History
					</NavigationBarItem>
					<NavigationBarItem value="doctor" href="/doctor" icon={iconSvg('info')}>Doctor</NavigationBarItem>
					<NavigationBarItem value="settings" href="/settings" icon={iconSvg('settings')}>Settings</NavigationBarItem>
				</NavigationBar>
			{/if}
		{/snippet}
		{#snippet main()}
			{#if showOnboarding}
				<main class="onboarding">
					<img class="brand" src={favicon} alt="" width="72" height="72" />
					<h1>Pixel Hotspot Manager</h1>
					<p>
						Pixel Hotspot Manager shows which devices are connected to this phone's hotspot right
						now, by name, with join and leave history.
					</p>
					<p>
						Clients become visible through a one-time Shizuku grant: the app asks Android's shell
						level for the hotspot's client list, which normal apps cannot read. Nothing leaves the
						phone. Notifications for joins are optional and live in Settings.
					</p>
					<p>
						Blocking a device from the detail screen drops it and bars rejoining until you unblock
						it — no password change needed, and other devices are unaffected.
					</p>
					<div class="actions">
						<Button disabled={waitingForGrant} onclick={() => continueOnboarding()}>
							{waitingForGrant ? 'Waiting for Shizuku permission…' : 'Continue'}
						</Button>
						<Button onclick={() => finishOnboarding()}>Skip for now</Button>
					</div>
				</main>
			{:else}
				{@render children()}
			{/if}
		{/snippet}
	</Scaffold>
</div>

<style>
	.shell {
		height: 100dvh;
	}
	.onboarding {
		max-width: 640px;
		margin: 0 auto;
		padding: 32px 16px;
		display: flex;
		flex-direction: column;
		gap: 16px;
	}
	.onboarding h1 {
		font-size: 24px;
		font-weight: 500;
	}
	.brand {
		display: block;
		margin-bottom: 4px;
	}
	.actions {
		display: flex;
		flex-wrap: wrap;
		gap: 8px;
		margin-top: 8px;
	}
</style>
