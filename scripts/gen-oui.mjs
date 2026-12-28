#!/usr/bin/env bun
/**
 * Generates src/lib/oui.json from the IEEE Registration Authority OUI list.
 *
 * Source: https://standards.ieee.org/develop/regauth/oui/oui.txt
 * Licence note: see third_party/IEEE-OUI-LICENSE.txt
 * Run: bun scripts/gen-oui.mjs
 */
import { writeFileSync } from 'node:fs';

const SOURCE_URL = 'https://standards.ieee.org/develop/regauth/oui/oui.txt';
const OUT = new URL('../src/lib/oui.json', import.meta.url);

const response = await fetch(SOURCE_URL);
if (!response.ok) {
	throw new Error(`IEEE OUI fetch failed: HTTP ${response.status} for ${SOURCE_URL}`);
}
const text = await response.text();

const map = new Map();
for (const line of text.split(/\r?\n/)) {
	// "00-11-22   (hex)\t\tVendor Name" (MA-L assignments)
	const m = line.match(/^([0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2})\s+\(hex\)\s+(.+?)\s*$/);
	if (!m) continue;
	const prefix = m[1].replaceAll('-', '').toLowerCase();
	const vendor = m[2].replace(/\s+/g, ' ').trim();
	if (prefix && vendor && !map.has(prefix)) map.set(prefix, vendor);
}

const sorted = Object.fromEntries([...map.entries()].sort(([a], [b]) => a.localeCompare(b)));
const json = JSON.stringify(sorted);
writeFileSync(OUT, json + '\n');
console.log(`oui entries: ${map.size}`);
console.log(`oui.json bytes: ${Buffer.byteLength(json) + 1}`);
console.log(`source: ${SOURCE_URL}`);
