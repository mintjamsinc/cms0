/**
 * Draws the engine's spectrum on a canvas of this page, frame by frame, until
 * it is stopped. The drawing is the screen's: a page that is not shown gets
 * no animation frames.
 */

import type { RadioEngine } from './engine.js';
import { drawSpectrum } from './spectrum-canvas.js';

export class SpectrumView {
	#raf = 0;

	start(canvas: HTMLCanvasElement, engine: RadioEngine): void {
		this.stop();
		const frame = () => {
			drawSpectrum(canvas, engine.readSpectrum());
			this.#raf = requestAnimationFrame(frame);
		};
		this.#raf = requestAnimationFrame(frame);
	}

	stop(): void {
		if (this.#raf) cancelAnimationFrame(this.#raf);
		this.#raf = 0;
	}
}
