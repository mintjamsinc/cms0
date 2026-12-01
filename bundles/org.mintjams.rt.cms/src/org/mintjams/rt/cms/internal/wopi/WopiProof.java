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

package org.mintjams.rt.cms.internal.wopi;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;
import java.util.Locale;

/**
 * The proof keys of an editor: the public halves of the key it signs its calls
 * to the WOPI host with, as its discovery publishes them.
 *
 * <p>An editor that has such a key signs every call: the access token, the URL
 * it calls and the time, with RSA and SHA-256. The signature travels in
 * {@code X-WOPI-Proof}, the time in {@code X-WOPI-TimeStamp}. A call that
 * verifies was made by the editor, for this URL, a moment ago: an access
 * token that got into other hands is of no use on its own.
 *
 * <p>The discovery names two keys, the current one and the one before it, so
 * that a key can be replaced while documents are open. An editor in the middle
 * of the change also sends {@code X-WOPI-ProofOld}, signed with the key
 * before. A call is accepted when the current key verifies either signature,
 * or the old key verifies {@code X-WOPI-Proof}.
 */
final class WopiProof {

	/** How far the time of a call may lie from the server's clock. */
	static final long MAX_AGE_MILLIS = 20L * 60 * 1000;

	/** The time stamp counts 100 ns from 0001-01-01T00:00:00Z; this is 1970-01-01. */
	private static final long TICKS_AT_UNIX_EPOCH = 621355968000000000L;
	private static final long TICKS_PER_MILLI = 10000L;

	private final PublicKey fCurrent;
	private final PublicKey fOld;

	WopiProof(PublicKey current, PublicKey old) {
		fCurrent = current;
		fOld = old;
	}

	/** An RSA public key from its modulus and exponent, each big-endian in Base64. */
	static PublicKey publicKey(String modulus, String exponent) throws GeneralSecurityException {
		try {
			BigInteger n = new BigInteger(1, Base64.getDecoder().decode(modulus.trim()));
			BigInteger e = new BigInteger(1, Base64.getDecoder().decode(exponent.trim()));
			return KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e));
		} catch (IllegalArgumentException ex) {
			throw new GeneralSecurityException("not Base64");
		}
	}

	/**
	 * Whether a call was signed by the editor.
	 *
	 * @param accessToken the access token as the call carries it (decoded)
	 * @param url the URL the editor called, query included, as it wrote it
	 * @param timestamp {@code X-WOPI-TimeStamp}
	 * @param proof {@code X-WOPI-Proof}
	 * @param proofOld {@code X-WOPI-ProofOld}, or null
	 */
	boolean verify(String accessToken, String url, String timestamp, String proof, String proofOld, long nowMillis) {
		if (accessToken == null || url == null || timestamp == null || proof == null) {
			return false;
		}
		long ticks;
		try {
			ticks = Long.parseLong(timestamp.trim());
		} catch (NumberFormatException ex) {
			return false;
		}
		long millis = (ticks - TICKS_AT_UNIX_EPOCH) / TICKS_PER_MILLI;
		if (Math.abs(nowMillis - millis) > MAX_AGE_MILLIS) {
			return false;
		}

		byte[] expected = expected(accessToken, url, ticks);
		return verify(fCurrent, expected, proof) ||
				verify(fCurrent, expected, proofOld) ||
				verify(fOld, expected, proof);
	}

	/**
	 * What the editor signs: the token, the URL in upper case and the time
	 * stamp, each preceded by its length in bytes as a 4-byte big-endian
	 * number.
	 */
	static byte[] expected(String accessToken, String url, long ticks) {
		byte[] token = accessToken.getBytes(StandardCharsets.UTF_8);
		byte[] upper = url.toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
		ByteArrayOutputStream out = new ByteArrayOutputStream(token.length + upper.length + 20);
		out.writeBytes(ByteBuffer.allocate(4).putInt(token.length).array());
		out.writeBytes(token);
		out.writeBytes(ByteBuffer.allocate(4).putInt(upper.length).array());
		out.writeBytes(upper);
		out.writeBytes(ByteBuffer.allocate(4).putInt(8).array());
		out.writeBytes(ByteBuffer.allocate(8).putLong(ticks).array());
		return out.toByteArray();
	}

	private static boolean verify(PublicKey key, byte[] expected, String signature) {
		if (key == null || signature == null || signature.isEmpty()) {
			return false;
		}
		try {
			Signature verifier = Signature.getInstance("SHA256withRSA");
			verifier.initVerify(key);
			verifier.update(expected);
			return verifier.verify(Base64.getDecoder().decode(signature.trim()));
		} catch (GeneralSecurityException | IllegalArgumentException ex) {
			return false;
		}
	}

}
