<script lang="ts">
	// Throwaway S7 gate route: proves the primary `material/svelte` package on device.
	import { Button, Dialog, List, ListItem, Menu, MenuItem, Search, Snackbar, Switch } from 'material/svelte';

	let switchOn = $state(false);
	let dialogOpen = $state(false);
	let menuOpen = $state(false);
	let query = $state('');
	let snackOpen = $state(false);
</script>

<h1>S7 material gate</h1>

<section>
	<h2>Switch</h2>
	<Switch bind:checked={switchOn} />
	<p>Switch checked: {switchOn ? 'true' : 'false'}</p>
</section>

<section>
	<h2>List</h2>
	<List>
		<ListItem headline="Row one" supportingText="First gate row" />
		<ListItem headline="Row two" supportingText="Second gate row" />
	</List>
</section>

<section>
	<h2>Dialog</h2>
	<Button onclick={() => (dialogOpen = true)}>Open dialog</Button>
	<Dialog
		open={dialogOpen}
		headline="Gate dialog"
		onclose={() => (dialogOpen = false)}
	>
		Dialog body text for the S7 gate.
		{#snippet actions()}
			<Button onclick={() => (dialogOpen = false)}>Close</Button>
		{/snippet}
	</Dialog>
</section>

<section>
	<h2>Menu</h2>
	<Button onclick={() => (menuOpen = true)}>Open menu</Button>
	<Menu open={menuOpen} onclose={() => (menuOpen = false)}>
		<MenuItem>Menu item one</MenuItem>
		<MenuItem>Menu item two</MenuItem>
	</Menu>
</section>

<section>
	<h2>Search</h2>
	<Search bind:value={query} aria-label="Gate search" />
	<p>Search value: {query}</p>
</section>

<section>
	<h2>Snackbar</h2>
	<Button onclick={() => (snackOpen = true)}>Show snackbar</Button>
	<Snackbar bind:open={snackOpen} message="Gate snackbar shown" />
</section>
