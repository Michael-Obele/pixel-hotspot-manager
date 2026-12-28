<script lang="ts">
	import { goto } from '$app/navigation';
	import { Chip, Chips } from 'material/svelte';
	import { db, type DeviceRecord, type SessionRecord } from '#lib/stores.js';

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

	<Chips
		class="filter-chips"
		value={selected}
		selection="single"
		aria-label="Filter by device"
		onchange={(e) => {
			const raw = (e as CustomEvent<{ value: string | string[] | null }>).detail?.value;
			const value = Array.isArray(raw) ? raw[0] : raw;
			if (value) selected = value;
		}}
	>
		<Chip value="all" selected={selected === 'all'}>All</Chip>
		{#each devices as device (device.fingerprint)}
			<Chip value={device.fingerprint} selected={selected === device.fingerprint}>
				{deviceLabel(device.fingerprint)}
			</Chip>
		{/each}
	</Chips>

	{#if liveSessions.loading}
		<p class="subtle">Loading history…</p>
	{:else if filtered.length === 0}
		<p class="subtle">
			{selected === 'all'
				? 'No history yet. Joined and left times appear here.'
				: 'No sessions recorded for this device yet.'}
		</p>
	{:else}
		{#each filtered as session (session.id ?? session.joinedAt)}
			<button
				type="button"
				class="history-row-btn"
				aria-label={`View ${deviceLabel(session.fingerprint)}`}
				onclick={() => goto(`/device/${encodeURIComponent(session.fingerprint)}`)}
			>
				<span class="row-text">
					<span class="headline">{deviceLabel(session.fingerprint)}</span>
					<span class="supporting">{sessionSupporting(session)}</span>
				</span>
			</button>
		{/each}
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
	/* Package chip height is a fixed 32px with no height token; zoom (a real
	   Chromium layout scale) brings the rendered pill to the 40px tap target. */
	:global(.filter-chips) {
		zoom: 1.25;
		min-height: 40px;
	}
	.subtle {
		color: var(--mtrl-sys-color-on-surface-variant);
	}
	/* Plain button rows: library ListItem has no reliable click event. */
	.history-row-btn {
		display: flex;
		align-items: center;
		width: 100%;
		min-height: 56px;
		margin: 0;
		padding: 10px 16px;
		border: 0;
		border-radius: 8px;
		background: none;
		font: inherit;
		color: inherit;
		text-align: left;
		cursor: pointer;
	}
	.history-row-btn:focus-visible {
		outline: 2px solid var(--mtrl-sys-color-primary);
		outline-offset: -2px;
	}
	.row-text {
		display: flex;
		flex-direction: column;
		gap: 2px;
		min-width: 0;
	}
	.headline {
		font-size: 16px;
		line-height: 1.35;
		color: var(--mtrl-sys-color-on-surface);
		overflow-wrap: anywhere;
	}
	.supporting {
		font-size: 14px;
		line-height: 1.4;
		color: var(--mtrl-sys-color-on-surface-variant);
		overflow-wrap: anywhere;
	}
</style>
