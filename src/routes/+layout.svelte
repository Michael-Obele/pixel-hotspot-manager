<script lang="ts">
	import 'material/styles/base';
	import { onMount } from 'svelte';
	import favicon from '#lib/assets/favicon.svg';
	import { initTheme } from '#lib/theme.js';
	import type { LayoutProps } from './$types';

	let { children }: LayoutProps = $props();

	onMount(() => {
		let cleanup: (() => void) | undefined;
		let cancelled = false;
		initTheme()
			.then((stop) => {
				if (cancelled) stop();
				else cleanup = stop;
			})
			.catch((e: unknown) => {
				console.warn('theme init failed', e);
			});
		return () => {
			cancelled = true;
			cleanup?.();
		};
	});
</script>

<svelte:head>
	<link rel="icon" href={favicon} />
</svelte:head>

{@render children()}
