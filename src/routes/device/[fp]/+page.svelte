<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import { page } from '$app/state';
	import * as v from 'valibot';
	import { Button, Card, Dialog, List, ListItem, Snackbar, TextField } from 'material/svelte';
	import { Phm, PhmValidated, autoBlockSuspects, syncWatchConfig, type PhmClient } from '#lib/phm.js';
	import {
		db,
		getSettings,
		liveDevices,
		markKnown,
		renameDevice,
		upsertSeenClients,
		type DeviceRecord,
		type SessionRecord
	} from '#lib/stores.js';

	const fp = decodeURIComponent(page.params.fp ?? '');

	const nameSchema = v.pipe(v.string(), v.trim(), v.maxLength(40));

	const live = liveDevices();
	const device = $derived<DeviceRecord | undefined>(
		(live.current ?? []).find((d) => d.fingerprint === fp) as DeviceRecord | undefined
	);

	let loaded = $state(false);
	let currentClient = $state<PhmClient | undefined>(undefined);
	let blockedMacs = $state<string[]>([]);
	let sessions = $state<SessionRecord[]>([]);
	let draftName = $state('');
	let draftDirty = $state(false);
	let confirmOpen = $state(false);
	let snackbarOpen = $state(false);
	let snackbarMessage = $state('');
	let sessionsError = $state<string | null>(null);

	const deviceMacs = $derived(device?.macs ?? [fp]);
	const isBlocked = $derived(
		deviceMacs.some((m) => blockedMacs.some((b) => b.toLowerCase() === m.toLowerCase()))
	);
	const status = $derived(isBlocked ? 'Blocked' : currentClient ? 'Connected' : 'Recently seen');
	const title = $derived(
		device?.displayName || device?.hostname || device?.vendor || fp.slice(0, 8)
	);

	const nameResult = $derived(v.safeParse(nameSchema, draftName));
	const nameValid = $derived(nameResult.success && nameResult.output.length > 0);
	const nameChanged = $derived(nameValid && nameResult.success && nameResult.output !== (device?.displayName ?? ''));

	function showSnack(message: string) {
		snackbarMessage = message;
		snackbarOpen = true;
	}

	function suspectName(): string {
		const target = ((live.current ?? []) as unknown as DeviceRecord[]).find(
			(d) => d.fingerprint === device?.suspectOf
		);
		return target?.displayName || target?.vendor || device?.suspectOf?.slice(0, 8) || 'a blocked device';
	}

	function relativeTime(iso: string): string {
		const then = Date.parse(iso);
		if (Number.isNaN(then)) return 'unknown time';
		const seconds = Math.max(0, Math.floor((Date.now() - then) / 1000));
		if (seconds < 45) return 'just now';
		const minutes = Math.floor(seconds / 60);
		if (minutes < 60) return `${minutes}m ago`;
		const hours = Math.floor(minutes / 60);
		if (hours < 24) return `${hours}h ago`;
		const days = Math.floor(hours / 24);
		return `${days}d ago`;
	}

	function formatDuration(ms: number): string {
		const minutes = Math.max(0, Math.floor(ms / 60000));
		if (minutes < 1) return '<1m';
		const hours = Math.floor(minutes / 60);
		if (hours < 1) return `${minutes}m`;
		const days = Math.floor(hours / 24);
		if (days < 1) return `${hours}h ${minutes % 60}m`;
		return `${days}d ${hours % 24}h`;
	}

	function sessionSupporting(session: SessionRecord): string {
		const startMs = Date.parse(session.joinedAt);
		const endMs = Date.parse(session.leftAt ?? new Date().toISOString());
		const when = session.leftAt
			? `left ${formatWhen(session.leftAt)}`
			: 'still connected';
		return `${when} · ${formatDuration(endMs - startMs)}`;
	}

	function formatWhen(iso: string): string {
		const d = new Date(iso);
		return Number.isNaN(d.getTime()) ? iso : d.toLocaleString();
	}

	async function loadSessions(): Promise<void> {
		try {
			const rows = (await db.sessions
				.where('byFingerprint')
				.equals(fp)
				.toArray()) as unknown as SessionRecord[];
			sessions = rows.sort((a, b) => b.joinedAt.localeCompare(a.joinedAt));
			sessionsError = null;
		} catch (e) {
			sessionsError = e instanceof Error ? e.message : String(e);
		}
	}

	async function refreshBlocked(): Promise<void> {
		try {
			const result = await Phm.getBlockedMacs();
			if (!result.degradedReason) blockedMacs = result.macs;
		} catch (e) {
			console.warn('getBlockedMacs failed', e);
		}
	}

	async function probe(): Promise<void> {
		try {
			const result = await PhmValidated.probeNow();
			if (!result.degradedReason) {
				currentClient = result.clients.find((c) => c.fingerprint === fp);
				const autoMacs = await upsertSeenClients(result.clients, undefined, new Set(blockedMacs.map((m) => m.toLowerCase())));
				if (autoMacs.length && (await autoBlockSuspects(autoMacs)).length) await refreshBlocked();
			} else {
				currentClient = undefined;
			}
		} catch (e) {
			console.warn('detail probe failed', e);
		}
		await loadSessions();
	}

	async function saveName(): Promise<void> {
		if (!nameResult.success) return;
		await renameDevice(fp, nameResult.output);
		draftDirty = false;
		await syncWatchConfig();
		showSnack('Name saved');
	}

	async function markKnownNow(): Promise<void> {
		await markKnown(fp);
		await syncWatchConfig();
		showSnack('Marked known');
	}

	async function copyValue(label: string, value: string): Promise<void> {
		try {
			await navigator.clipboard.writeText(value);
		} catch {
			const ta = document.createElement('textarea');
			ta.value = value;
			ta.style.position = 'fixed';
			ta.style.opacity = '0';
			document.body.appendChild(ta);
			ta.select();
			try {
				document.execCommand('copy');
			} finally {
				ta.remove();
			}
		}
		showSnack(`Copied ${label}`);
	}

	async function confirmBlockAction(): Promise<void> {
		confirmOpen = false;
		const mac = fp;
		try {
			const result = isBlocked ? await Phm.unblockClient({ mac }) : await Phm.blockClient({ mac });
			if (result.ok) {
				showSnack(isBlocked ? 'Device unblocked' : 'Device blocked');
			} else {
				showSnack(`Failed: ${result.reason ?? result.error ?? 'unknown reason'}`);
			}
		} catch (e) {
			showSnack(`Failed: ${e instanceof Error ? e.message : String(e)}`);
		}
		await refreshBlocked();
		await probe();
	}

	$effect(() => {
		if (device && !draftDirty) {
			draftName = device.displayName;
		}
	});

	onMount(() => {
		let pollTimer: ReturnType<typeof setInterval> | undefined;
		let cancelled = false;
		(async () => {
			await refreshBlocked();
			await probe();
			loaded = true;
			const settings = await getSettings();
			if (cancelled) return;
			pollTimer = setInterval(() => {
				void probe();
			}, settings.probeIntervalSeconds * 1000);
		})();
		return () => {
			cancelled = true;
			if (pollTimer) clearInterval(pollTimer);
		};
	});
</script>

<main>
	<h1 class="device-title">{title}</h1>

	{#if !device}
		{#if loaded}
			<section>
				<p>Device not found.</p>
				<Button onclick={() => goto('/')}>Back to devices</Button>
			</section>
		{:else}
			<p class="subtle">Loading…</p>
		{/if}
	{:else}
		<section aria-label="Name">
			<TextField
				label="Device name"
				bind:value={draftName}
				oninput={() => (draftDirty = true)}
			/>
			<Button disabled={!nameChanged} onclick={() => saveName()}>Save name</Button>
			{#if !nameValid && draftName.trim().length > 0}
				<p class="subtle">Name must be 1–40 characters.</p>
			{/if}
			{#if !device.known}
				<Button onclick={() => markKnownNow()}>Mark known</Button>
			{/if}
		</section>

		<section aria-label="Details">
			<h2>Details</h2>
			<List>
				<ListItem
					headline="MAC addresses"
					supportingText={device.macs.join(' · ') || fp}
				/>
				<ListItem
					headline="IP address"
					supportingText={currentClient?.ip ?? 'Not connected'}
				/>
				<ListItem headline="Vendor" supportingText={device.vendor || 'Unknown vendor'} />
				<ListItem
					headline="Hostname"
					supportingText={currentClient?.hostname || device.hostname || 'Unknown'}
				/>
				<ListItem
					headline="First seen"
					supportingText={`${formatWhen(device.firstSeenAt)} (${relativeTime(device.firstSeenAt)})`}
				/>
				<ListItem
					headline="Last seen"
					supportingText={`${formatWhen(device.lastSeenAt)} (${relativeTime(device.lastSeenAt)})`}
				/>
				<ListItem headline="Status" supportingText={status} />
			</List>
		</section>

		{#if device.suspectOf && !isBlocked}
			<section aria-label="Possible return">
				<Card>
					<div class="banner-body">
						<p>
							Possible return of {suspectName()}
						</p>
						<p class="subtle">
							If this is your device: on it, set this hotspot's Wi-Fi privacy to “Use device MAC” so its
							address stops rotating — then a block will stick permanently.
						</p>
						<Button onclick={() => (confirmOpen = true)}>Block this device</Button>
					</div>
				</Card>
			</section>
		{/if}

		<section aria-label="Connection history">
			<h2>Connection history</h2>
			{#if sessionsError}
				<p class="subtle">Local store unavailable ({sessionsError}).</p>
			{:else if sessions.length === 0}
				<p class="subtle">No recorded sessions yet.</p>
			{:else}
				<List>
					{#each sessions as session (session.id ?? session.joinedAt)}
						<ListItem
							headline={formatWhen(session.joinedAt)}
							supportingText={sessionSupporting(session)}
						/>
					{/each}
				</List>
			{/if}
		</section>

		<section aria-label="Actions" class="actions">
			{#if isBlocked}
				<Button onclick={() => (confirmOpen = true)}>Unblock device</Button>
			{:else}
				<Button onclick={() => (confirmOpen = true)}>Block device</Button>
			{/if}
			<Button onclick={() => copyValue('MAC', fp)}>Copy MAC</Button>
			<Button disabled={!currentClient?.ip} onclick={() => currentClient?.ip && copyValue('IP', currentClient.ip)}>
				Copy IP
			</Button>
		</section>

		<Dialog
			open={confirmOpen}
			headline={isBlocked ? 'Unblock this device?' : 'Block this device?'}
			onclose={() => (confirmOpen = false)}
		>
			{#if isBlocked}
				This device will be able to rejoin the hotspot again.
			{:else}
				This device will be dropped from the hotspot and cannot rejoin until you unblock it.
				Other devices are unaffected.
			{/if}
			{#snippet actions()}
				<Button onclick={() => (confirmOpen = false)}>Cancel</Button>
				<Button onclick={() => confirmBlockAction()}>{isBlocked ? 'Unblock' : 'Block'}</Button>
			{/snippet}
		</Dialog>
	{/if}

	<Snackbar bind:open={snackbarOpen} message={snackbarMessage} />
</main>

<style>
	main {
		max-width: 720px;
		margin: 0 auto;
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 20px;
	}
	h1 {
		font-size: 22px;
		font-weight: 500;
	}
	h2 {
		font-size: 16px;
		font-weight: 500;
		margin: 8px 0;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
	.device-title {
		font-size: 22px;
		font-weight: 500;
	}
	.banner-body {
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 8px;
		align-items: flex-start;
	}
	.actions {
		display: flex;
		flex-wrap: wrap;
		gap: 8px;
	}
	section {
		display: flex;
		flex-direction: column;
		gap: 8px;
		align-items: flex-start;
	}
</style>
