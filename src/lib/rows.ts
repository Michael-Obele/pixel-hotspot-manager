import { goto } from '$app/navigation';

/**
 * Keyboard activation for device rows (shared by Home and History):
 * Enter/Space on a focused row navigates to the device detail route.
 */
export function rowKeydown(event: KeyboardEvent, fingerprint: string): void {
	if (event.key === 'Enter' || event.key === ' ') {
		event.preventDefault();
		void goto(`/device/${encodeURIComponent(fingerprint)}`);
	}
}
