<script lang="ts">
	import 'material/styles/base';
	import { onMount } from 'svelte';
	import { Button } from 'material/svelte';
	import favicon from '#lib/assets/favicon.svg';
	import { initTheme } from '#lib/theme.js';
	import { getSettings, updateSettings } from '#lib/stores.js';
	import { PhmValidated } from '#lib/phm.js';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	let showOnboarding = $state(false);
	let waitingForGrant = $state(false);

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

{#if showOnboarding}
	<main class="onboarding">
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

<style>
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
	.actions {
		display: flex;
		flex-wrap: wrap;
		gap: 8px;
		margin-top: 8px;
	}
</style>
