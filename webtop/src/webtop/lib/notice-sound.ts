/**
 * The sounds of notices (lib/notifications.ts, `sound`), made by the shell
 * with the Web Audio API — no sound files. `chime` is two soft tones, once;
 * `ring` is a double tone every two seconds, for as long as it is not
 * stopped (the shell stops it when the notice's toast goes).
 *
 * A browser lets a page play sound only after the user has interacted with
 * it; the desktop has been used by then. When sound cannot be played the
 * toast is shown all the same.
 */

import type { NoticeSound } from './notifications.js';

const RING_EVERY_MS = 2000;
const VOLUME = 0.08;

let context: AudioContext | null = null;

function audio(): AudioContext | null {
	try {
		if (!context) context = new AudioContext();
		if (context.state === 'suspended') void context.resume().catch(() => { /* not allowed yet */ });
		return context;
	} catch {
		return null;
	}
}

/** Tones at the given frequencies, one after the other, each `length` seconds. */
function tones(frequencies: number[], length: number, gap: number) {
	const ctx = audio();
	if (!ctx) return;
	const start = ctx.currentTime;
	frequencies.forEach((frequency, i) => {
		const at = start + i * (length + gap);
		const osc = ctx.createOscillator();
		const gain = ctx.createGain();
		osc.frequency.value = frequency;
		gain.gain.setValueAtTime(0, at);
		gain.gain.linearRampToValueAtTime(VOLUME, at + 0.02);
		gain.gain.linearRampToValueAtTime(0, at + length);
		osc.connect(gain).connect(ctx.destination);
		osc.start(at);
		osc.stop(at + length + 0.02);
	});
}

/** Plays the sound; returns how to stop it (a `chime` stops by itself). */
export function playNoticeSound(sound: NoticeSound): () => void {
	if (sound === 'chime') {
		tones([880, 1320], 0.18, 0.04);
		return () => { /* over by itself */ };
	}
	const ring = () => tones([880, 880], 0.3, 0.1);
	ring();
	const timer = setInterval(ring, RING_EVERY_MS);
	return () => clearInterval(timer);
}
