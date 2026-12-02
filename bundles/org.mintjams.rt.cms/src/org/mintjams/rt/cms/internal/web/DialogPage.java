/*
 * Copyright (c) 2026 MintJams Inc.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */


package org.mintjams.rt.cms.internal.web;

/**
 * The frame of the few pages the CMS itself serves to a browser outside
 * Webtop — the approval page of an MCP client, the page a linked account's
 * popup ends on. They are drawn as a Webtop dialog: the glass frame and the
 * island inside it, on a quiet backdrop, in the colours of Webtop's light and
 * dark themes (webtop-app.css).
 *
 * <p>Such a page is served before Webtop is, and may be under a policy that
 * loads nothing, so the values are repeated here rather than linked, the fonts
 * are the ones Webtop falls back to, and the theme follows the browser's
 * colour scheme. The style needs nothing but inline styles to be allowed.
 *
 * <p>What a page may put in its body: {@code p}, {@code p.lead},
 * {@code p.note}, {@code p.error}, a {@code dl} of {@code div > dt + dd}
 * lines, {@code span.badge} (and {@code .write}), and {@code p.actions} with
 * {@code button} or {@code a.button} (and {@code .primary}).
 */
public final class DialogPage {

	private DialogPage() {}

	private static final String STYLE = ""
			+ ":root{color-scheme:light dark;--bg:#eceff7;--glow-a:rgb(0 91 193/.18);--glow-b:rgb(79 76 205/.14);"
			+ "--text:rgb(26 27 31);--soft:rgb(26 27 31/.65);--primary:rgb(0 91 193);--primary-fill:rgb(0 91 193/.9);"
			+ "--on-primary:#fff;--neutral:rgb(93 94 99);--neutral-fill:rgb(93 94 99/.9);--on-neutral:#fff;"
			+ "--info:rgb(76 74 202);--info-bg:rgb(76 74 202/.05);--info-line:rgb(76 74 202/.3);"
			+ "--warning:rgb(158 61 0);--warning-bg:rgb(158 61 0/.08);--danger:rgb(186 26 26);"
			+ "--danger-bg:rgb(186 26 26/.05);--danger-line:rgb(186 26 26/.3);--frame-bg:rgb(226 227 231/.4);"
			+ "--frame-line:rgb(255 255 255/.3);--frame-shadow:0 0 0 1px rgb(0 0 0/.05),0 30px 80px rgb(0 0 0/.25);"
			+ "--island-bg:rgb(249 250 253/.96);--island-rim:#fff;--island-shadow:0 0 0 1px rgb(26 27 31/.04),"
			+ "0 18px 40px -24px rgb(26 27 31/.35);--line:rgb(26 27 31/.08);--panel:rgb(241 240 245/.7);"
			+ "--ring:rgb(0 91 193/.25)}"
			+ "@media (prefers-color-scheme:dark){:root{--bg:#121317;--glow-a:rgb(173 198 255/.14);"
			+ "--glow-b:rgb(194 193 255/.1);--text:rgb(227 226 231);--soft:rgb(227 226 231/.65);"
			+ "--primary:rgb(173 198 255);--primary-fill:rgb(173 198 255/.9);--on-primary:rgb(0 46 105);"
			+ "--neutral:rgb(198 198 203);--neutral-fill:rgb(198 198 203/.9);--on-neutral:rgb(47 48 52);"
			+ "--info:rgb(194 193 255);--info-bg:rgb(194 193 255/.05);--info-line:rgb(194 193 255/.3);"
			+ "--warning:rgb(255 181 149);--warning-bg:rgb(255 181 149/.1);--danger:rgb(255 180 171);"
			+ "--danger-bg:rgb(255 180 171/.05);--danger-line:rgb(255 180 171/.3);--frame-bg:rgb(70 70 75/.4);"
			+ "--frame-line:rgb(255 255 255/.1);--frame-shadow:0 0 0 1px rgb(173 198 255/.05),"
			+ "0 30px 80px rgb(173 198 255/.15);--island-bg:rgb(33 34 40/.94);--island-rim:rgb(255 255 255/.12);"
			+ "--island-shadow:inset 0 1px 0 rgb(255 255 255/.05),0 18px 40px -24px rgb(0 0 0/.7);"
			+ "--line:rgb(241 240 245/.1);--panel:rgb(47 48 52/.6);--ring:rgb(173 198 255/.3)}}"
			+ "*,*::before,*::after{box-sizing:border-box}"
			+ "html{font-family:\"InterVariable\",\"Noto Sans JP Variable\",ui-sans-serif,-apple-system,system-ui,"
			+ "\"Segoe UI\",Helvetica,Arial,sans-serif;font-size:16px}"
			+ "body{margin:0;min-height:100vh;display:grid;place-items:center;padding:1.5rem 1rem;font-size:13px;"
			+ "font-weight:500;line-height:1.6;color:var(--text);background:radial-gradient(60rem 40rem at 10% 0%,"
			+ "var(--glow-a),transparent 60%),radial-gradient(50rem 40rem at 100% 100%,var(--glow-b),transparent 60%),"
			+ "var(--bg);background-attachment:fixed}"
			+ ".frame{width:100%;max-width:28rem;padding:.5rem;border:1px solid var(--frame-line);"
			+ "border-radius:1.25rem;background:var(--frame-bg);box-shadow:var(--frame-shadow);"
			+ "-webkit-backdrop-filter:blur(1.5rem);backdrop-filter:blur(1.5rem)}"
			+ ".island{border:1.5px solid var(--island-rim);border-radius:1rem;background:var(--island-bg);"
			+ "box-shadow:var(--island-shadow);overflow:hidden}"
			+ "header{display:flex;align-items:center;gap:.625rem;padding:.75rem 1rem;"
			+ "border-bottom:1px solid var(--line)}"
			+ ".logo{flex:none;width:1.25rem;height:1.25rem;fill:currentColor}"
			+ "h1{margin:0;font-size:15px;font-weight:700}"
			+ ".body{padding:1rem}"
			+ "p{margin:0}p+p{margin-top:.5rem}"
			+ "b{font-weight:700}"
			+ ".lead{font-size:14px}"
			+ "dl{margin:1rem 0;border:1px solid var(--line);border-radius:.75rem;background:var(--panel);"
			+ "overflow:hidden}"
			+ "dl div{display:grid;grid-template-columns:7.5rem minmax(0,1fr);gap:.75rem;padding:.5rem .75rem}"
			+ "dl div+div{border-top:1px solid var(--line)}"
			+ "dt{font-size:12px;line-height:1.75;color:var(--soft)}"
			+ "dd{margin:0;font-weight:600;overflow-wrap:anywhere}"
			+ ".badge{display:inline-block;padding:0 .625rem;border-radius:9999px;font-size:12px;line-height:1.75;"
			+ "color:var(--info);background:var(--info-bg);box-shadow:inset 0 0 0 1px var(--info-line)}"
			+ ".badge.write{color:var(--warning);background:var(--warning-bg);"
			+ "box-shadow:inset 0 0 0 1px var(--warning)}"
			+ ".note{font-size:12px;color:var(--soft)}"
			+ ".error{margin-bottom:1rem;padding:.5rem .75rem;border:1px solid var(--danger-line);border-radius:.5rem;"
			+ "background:var(--danger-bg);color:var(--danger)}"
			+ ".error:last-child{margin-bottom:0}"
			+ ".actions{display:flex;flex-wrap:wrap;justify-content:flex-end;gap:.5rem;margin-top:1.25rem}"
			+ "button,.button{min-width:6.5rem;padding:.375rem 1rem;border:1px solid var(--neutral);"
			+ "border-radius:9999px;background:var(--neutral-fill);color:var(--on-neutral);font:inherit;"
			+ "text-align:center;text-decoration:none;white-space:nowrap;cursor:pointer;"
			+ "transition:background-color .15s}"
			+ "button:hover,.button:hover{background:var(--neutral)}"
			+ ".primary{border-color:var(--primary);background:var(--primary-fill);color:var(--on-primary)}"
			+ ".primary:hover{background:var(--primary)}"
			+ "button:focus-visible,.button:focus-visible{outline:3px solid var(--ring);outline-offset:2px}"
			+ "@media (max-width:26rem){.actions>*{flex:1}dl div{grid-template-columns:1fr;gap:0}}";

	/** The Webtop mark (webtop/assets/icons/logo_*.svg), drawn in the text colour. */
	private static final String LOGO = "<svg class=\"logo\" viewBox=\"0 0 288 288\" aria-hidden=\"true\"><path d=\""
			+ "M0,0v288h288V0H0ZM130,192.78c8.82,0,18.18-1.98,24.12-4.75l3.6,19.21c-5.22,2.77-16.74,5.94-31.5,"
			+ "5.94-38.52,0-61.92-26.53-61.92-67.32,0-43.96,27.9-70.49,64.98-70.49,14.58,0,24.84,3.37,29.34,5.94l-4.68,"
			+ "19.4c-5.76-2.77-13.86-5.15-23.76-5.15-24.66,0-42.48,17.03-42.48,49.1,0,29.51,15.48,48.12,42.3,"
			+ "48.12ZM224.86,135.76c-1.98-.4-3.96-.59-6.66-.59-10.44,0-17.82,7.33-19.8,18.41-.36,2.18-.54,4.75-.54,"
			+ "7.33v50.09h-22.14v-65.34c0-13.07-.18-22.57-.72-31.08h19.08l.9,18.22h.54c4.32-13.46,14.58-20.39,"
			+ "24.12-20.39,2.16,0,3.42.2,5.22.59v22.76Z\"/></svg>";

	/**
	 * The page as an HTML document. {@code body} is HTML and must already be
	 * escaped; {@code script} is the source of a script to run at the end of
	 * the page, or {@code null} for a page with none.
	 */
	public static String render(String language, String title, String body, String script) {
		return "<!DOCTYPE html><html lang=\"" + escape(language) + "\"><head><meta charset=\"utf-8\">"
				+ "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
				+ "<title>" + escape(title) + "</title><style>" + STYLE + "</style></head>"
				+ "<body><main class=\"frame\"><div class=\"island\"><header>" + LOGO + "<h1>" + escape(title)
				+ "</h1></header><div class=\"body\">" + body + "</div></div></main>"
				+ ((script != null) ? "<script>" + script + "</script>" : "") + "</body></html>";
	}

	private static String escape(String text) {
		return (text == null) ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
				.replace("\"", "&quot;").replace("'", "&#39;");
	}

}
