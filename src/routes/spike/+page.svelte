<script lang="ts">
	import { onMount } from 'svelte';
	import { Spike } from '#lib/spike.js';
	import { Phm } from '#lib/phm.js';
	import type { PluginListenerHandle } from '@capacitor/core';

	// Throwaway spike harness (S2-S6). Plain HTML only; no Material components (S7 not run).
	let output = $state('');
	let mac = $state('');
	let connectIp = $state('');
	let connectPort = $state('');

	function show(label: string, value: unknown) {
		const text = value instanceof Error ? value.message : JSON.stringify(value, null, 2);
		output = label + '\n' + text + '\n---\n' + output;
	}

	async function run(label: string, fn: () => Promise<unknown>) {
		try {
			show(label, await fn());
		} catch (e) {
			show(label, e instanceof Error ? { error: e.message } : { error: String(e) });
		}
	}

	let listenerHandle: PluginListenerHandle | undefined;
	let tetheringListenerHandle: PluginListenerHandle | undefined;
	let phmJoinedHandle: PluginListenerHandle | undefined;
	let phmLeftHandle: PluginListenerHandle | undefined;

	onMount(() => {
		Spike.addListener('softApCallbackEvent', (event) => {
			show('event softApCallbackEvent', event);
		})
			.then((handle) => {
				listenerHandle = handle;
			})
			.catch((e: unknown) => {
				show('addListener softApCallbackEvent failed', {
					error: e instanceof Error ? e.message : String(e)
				});
			});

		Spike.addListener('tetheringEvent', (event) => {
			show('event tetheringEvent', event);
		})
			.then((handle) => {
				tetheringListenerHandle = handle;
			})
			.catch((e: unknown) => {
				show('addListener tetheringEvent failed', {
					error: e instanceof Error ? e.message : String(e)
				});
			});

		Phm.addListener('clientJoined', (event) => {
			show('event clientJoined', event);
		})
			.then((handle) => {
				phmJoinedHandle = handle;
			})
			.catch((e: unknown) => {
				show('addListener clientJoined failed', {
					error: e instanceof Error ? e.message : String(e)
				});
			});

		Phm.addListener('clientLeft', (event) => {
			show('event clientLeft', event);
		})
			.then((handle) => {
				phmLeftHandle = handle;
			})
			.catch((e: unknown) => {
				show('addListener clientLeft failed', {
					error: e instanceof Error ? e.message : String(e)
				});
			});

		return () => {
			listenerHandle?.remove();
			tetheringListenerHandle?.remove();
			phmJoinedHandle?.remove();
			phmLeftHandle?.remove();
		};
	});
</script>

<h1>Pixel Hotspot Manager spike harness</h1>
<p>Throwaway trials S2-S6. Disconnect needs an explicit MAC and stays disabled until the native debug flag is flipped.</p>

<p>
	<button onclick={() => run('trialSoftApCallback', () => Spike.trialSoftApCallback())}>
		S2 register SoftApCallback
	</button>
	<button onclick={() => run('trialSoftApUnregister', () => Spike.trialSoftApUnregister())}>
		S2 unregister SoftApCallback
	</button>
</p>
<p>
	<button onclick={() => run('trialArpRead', () => Spike.trialArpRead())}>S3 read ARP</button>
	<button onclick={() => run('trialSweep', () => Spike.trialSweep())}>S4 sweep /24</button>
	<button onclick={() => run('trialConnectSweep', () => Spike.trialConnectSweep())}>
		Connect sweep
	</button>
	<button onclick={() => run('trialNeighNetlink', () => Spike.trialNeighNetlink())}>
		Netlink neighbours
	</button>
	<button
		onclick={() => run('trialBoundConnectSweep', () => Spike.trialBoundConnectSweep())}
	>
		Bound sweep
	</button>
</p>
<p>
	<button onclick={() => run('trialDisconnectList', () => Spike.trialDisconnectList())}>
		S5 list disconnect methods
	</button>
</p>
<p>
	<label>
		MAC
		<input bind:value={mac} placeholder="aa:bb:cc:dd:ee:ff" />
	</label>
	<button onclick={() => run('trialDisconnect', () => Spike.trialDisconnect({ mac }))}>
		S5 try disconnect (debug-gated)
	</button>
</p>
<p>
	<label>
		IP
		<input bind:value={connectIp} placeholder="10.118.67.160" />
	</label>
	<label>
		Port
		<input bind:value={connectPort} placeholder="443" />
	</label>
	<button
		onclick={() =>
			run('trialConnectOne', () =>
				Spike.trialConnectOne({ ip: connectIp, port: Number(connectPort) })
			)}
	>
		Connect one
	</button>
	<button
		onclick={() =>
			run('trialBoundConnect', () =>
				Spike.trialBoundConnect({ ip: connectIp, port: Number(connectPort) })
			)}
	>
		Bound connect
	</button>
</p>
<p>
	<button onclick={() => run('trialTetheringCallback', () => Spike.trialTetheringCallback())}>
		Tethering callback
	</button>
	<button onclick={() => run('trialShizukuArp', () => Spike.trialShizukuArp())}>Shizuku ARP</button>
</p>
<p>
	<button onclick={() => run('trialWatchStart', () => Spike.trialWatchStart())}>S6 start watch</button>
	<button onclick={() => run('trialWatchStop', () => Spike.trialWatchStop())}>S6 stop watch</button>
</p>

<h2>PHM product plugin</h2>
<p>
	<button onclick={() => run('Phm.getCapabilities', () => Phm.getCapabilities())}>
		PHM capabilities
	</button>
	<button onclick={() => run('Phm.getClients', () => Phm.getClients())}>PHM clients</button>
	<button onclick={() => run('Phm.probeNow', () => Phm.probeNow())}>PHM probe</button>
</p>

<pre>{output}</pre>
