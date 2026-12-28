/**
 * Rotating-MAC suspect linking (pure helpers, no DB/native access).
 *
 * A client that randomises its MAC reappears as a brand-new fingerprint, so
 * the SoftAp blocked list (MAC-only) cannot stop it twice. Linking rules:
 * - suspect: exact case-insensitive hostname match to a blocked or known
 *   device (the pre-existing M9 behaviour, kept as the manual banner).
 * - auto-block: the suspect's target is *blocked*, the new MAC is locally
 *   administered (randomised), and either the client reclaimed the target's
 *   last IP or rejoined within AUTO_REBLOCK_WINDOW_MS of the target's last
 *   sighting. Hostname-only matches never auto-block.
 */

export const AUTO_REBLOCK_WINDOW_MS = 30 * 60 * 1000;

export type RotationCandidate = {
	fingerprint: string;
	hostname: string;
	lastIp?: string;
	lastSeenAt: string;
	known: boolean;
	blocked: boolean;
};

export type RotationClient = {
	fingerprint: string;
	mac: string;
	hostname: string;
	ip?: string | null;
	firstSeenAt?: string;
	lastSeenAt?: string;
};

export type RotationVerdict = {
	suspectOf: string | null;
	autoBlock: boolean;
};

/** True when the MAC's first octet has the locally-administered bit (0x02) set. */
export function isLocallyAdministeredMac(mac: string): boolean {
	const match = /^([0-9a-fA-F]{2})[:.-]/.exec(mac.trim());
	if (!match) return false;
	return (Number.parseInt(match[1], 16) & 0x02) !== 0;
}

function sameIp(a?: string | null, b?: string): boolean {
	return Boolean(a?.trim() && b?.trim() && a.trim() === b.trim());
}

function rejoinedWithin(client: RotationClient, candidate: RotationCandidate, nowIso: string): boolean {
	const rejoin = Date.parse(client.firstSeenAt ?? client.lastSeenAt ?? nowIso);
	const seen = Date.parse(candidate.lastSeenAt);
	if (Number.isNaN(rejoin) || Number.isNaN(seen)) return false;
	const gap = rejoin - seen;
	return gap >= 0 && gap <= AUTO_REBLOCK_WINDOW_MS;
}

export function evaluateRotationSuspect(
	client: RotationClient,
	candidates: readonly RotationCandidate[],
	nowIso: string
): RotationVerdict {
	const hostname = client.hostname?.trim().toLowerCase() ?? '';
	if (!hostname) return { suspectOf: null, autoBlock: false };

	const scored = candidates
		.filter(
			(o) =>
				o.fingerprint.toLowerCase() !== client.fingerprint.toLowerCase() &&
				o.hostname &&
				o.hostname.toLowerCase() === hostname &&
				(o.blocked || o.known)
		)
		.map((o) => ({
			candidate: o,
			ipMatch: sameIp(client.ip, o.lastIp),
			recent: rejoinedWithin(client, o, nowIso),
			score: (o.blocked ? 2 : 0) + (sameIp(client.ip, o.lastIp) ? 2 : 0) + (rejoinedWithin(client, o, nowIso) ? 1 : 0)
		}))
		.sort((a, b) => b.score - a.score || a.candidate.fingerprint.localeCompare(b.candidate.fingerprint));

	const best = scored[0];
	if (!best) return { suspectOf: null, autoBlock: false };

	const autoBlock =
		best.candidate.blocked &&
		isLocallyAdministeredMac(client.mac) &&
		(best.ipMatch || best.recent);
	return { suspectOf: best.candidate.fingerprint, autoBlock };
}
