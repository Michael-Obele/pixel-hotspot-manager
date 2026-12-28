<script lang="ts">
	import { goto } from '$app/navigation';
	import { Button, IconButton, List, ListItem } from 'material/svelte';
	import { db, type DeviceRecord, type SessionRecord } from '#lib/stores.js';
	import { ICON_PATHS } from '#lib/icons.js';
	import { rowKeydown } from '#lib/rows.js';

	let selected = $state<string>('all');

	const liveSessions = db.sessions.liveAll();
	const liveDevices = db.devices.liveAll();

	const devices = $derived<DeviceRecord[]>(
		((liveDevices.current ?? []) as unknown as DeviceRecord[]).slice()
	);
	const deviceByFp = $derived(new Map(devices.map((d) => [d.fingerprint, d])));

	const sessions = $derived<SessionRecord[]>(
		(((liveSessions.current ?? []) as unknown as SessionRecord[])
			.slice()
			.sort((a, b) => b.joinedAt.localeCompare(a.joinedAt)))
	);

	const filtered = $derived(
		selected === 'all' ? sessions : sessions.filter((s) => s.fingerprint === selected)
	);

	function deviceLabel(fp: string): string {
		const d = deviceByFp.get(fp);
		if (!d) return fp.slice(0, 8);
		return d.displayName || d.vendor || (d.macs.at(-1) ?? fp).slice(0, 8);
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
		return `${Math.floor(hours / 24)}d ago`;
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
		const left = session.leftAt ? `left ${relativeTime(session.leftAt)}` : 'still connected';
		return `joined ${relativeTime(session.joinedAt)} · ${left} · ${formatDuration(endMs - startMs)}`;
	}
</script>

<main>
	<header>
		<IconButton aria-label="Back to devices" onclick={() => goto('/')}>
			<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" focusable="false">
				<path d={ICON_PATHS.arrowBack} />
			</svg>
		</IconButton>
		<h1>History</h1>
	</header>

	<div class="filters" role="group" aria-label="Filter by device">
		<Button disabled={selected === 'all'} onclick={() => (selected = 'all')}>All</Button>
		{#each devices as device (device.fingerprint)}
			<Button
				disabled={selected === device.fingerprint}
				onclick={() => (selected = device.fingerprint)}
			>
				{deviceLabel(device.fingerprint)}
			</Button>
		{/each}
	</div>

	{#if liveSessions.loading}
		<p class="subtle">Loading history…</p>
	{:else if filtered.length === 0}
		<p class="subtle">
			{selected === 'all'
				? 'No history yet. Joined and left times appear here.'
				: 'No sessions recorded for this device yet.'}
		</p>
	{:else}
		<List>
			{#each filtered as session (session.id ?? session.joinedAt)}
				<ListItem
					class="history-row"
					tabindex={0}
					onclick={() => goto(`/device/${encodeURIComponent(session.fingerprint)}`)}
					onkeydown={(event) => rowKeydown(event, session.fingerprint)}
					headline={deviceLabel(session.fingerprint)}
					supportingText={sessionSupporting(session)}
				/>
			{/each}
		</List>
	{/if}
</main>

<style>
	main {
		max-width: 720px;
		margin: 0 auto;
		padding: 16px;
		display: flex;
		flex-direction: column;
		gap: 16px;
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
	.filters {
		display: flex;
		flex-wrap: wrap;
		gap: 8px;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
	:global(.history-row) {
		cursor: pointer;
	}
	:global(.history-row:focus-visible) {
		outline: 2px solid var(--mtrl-sys-color-primary);
		outline-offset: 2px;
	}
</style>
