package net.i2p.crypto;

/*
 * As pulled from https://github.com/nahi/siphash-java-inline
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * *WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * <p>SipHash implementation with hand inlining the SIPROUND.
 * <p>
 * The round is fourteen steps, labelled A through N below, and the order the
 * source writes them in is not the order they depend on. The two chains are
 * independent until H and K, which is what makes the hand reordering worth
 * having: a core can run the two chains side by side instead of serialising
 * fourteen dependent arithmetic operations.
 * <figure class="diagram">
 * <svg class="dgm" viewBox="0 0 940 116" role="img" aria-labelledby="sipround-title sipround-desc" xmlns="http://www.w3.org/2000/svg" style="min-width:940px">
 * <title id="sipround-title">The two dependency chains inside one SIPROUND</title>
 * <desc id="sipround-desc">Steps A B C D H I J and steps E F G K L M N form two chains that can run side by side; the first cross dependency is H, which needs D and G, and the second is K, which needs C and G.</desc>
 * <defs>
 * <marker id="sipround-head" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path class="dgm-head" d="M 0 0 L 10 5 L 0 10 z"/></marker>
 * </defs>
 * <text class="dgm-heading" x="24" y="26">Two chains, independent until H and K</text>
 * <g class="dgm-arrow">
 * <path d="M 536 60 L 518 60 M 422 60 L 404 60" marker-end="url(#sipround-head)"/>
 * <path d="M 404 84 L 422 84 M 518 84 L 536 84" marker-end="url(#sipround-head)"/>
 * </g>
 * <text class="dgm-label" x="470" y="64" text-anchor="middle">H needs D and G</text>
 * <text class="dgm-label" x="470" y="88" text-anchor="middle">K needs C and G</text>
 * <rect class="dgm-node" x="24" y="44" width="380" height="56" rx="6"/>
 * <text class="dgm-name" x="214" y="66" text-anchor="middle">A B C D H I J</text>
 * <text class="dgm-sub" x="214" y="84" text-anchor="middle">v0 and v1, then v3</text>
 * <rect class="dgm-node" x="536" y="44" width="380" height="56" rx="6"/>
 * <text class="dgm-name" x="726" y="66" text-anchor="middle">E F G K L M N</text>
 * <text class="dgm-sub" x="726" y="84" text-anchor="middle">v2 and v3, then v1</text>
 * </svg>
 * </figure>
 * <table class="doc-table">
 * <caption>The fourteen steps of one SIPROUND and what each waits for</caption>
 * <thead><tr><th>Step</th><th>Operation</th><th>Depends on</th></tr></thead>
 * <tbody>
 * <tr><td>A</td><td>v0 += v1</td><td>-</td></tr>
 * <tr><td>B</td><td>v1 = ROTL(v1, 13)</td><td>A</td></tr>
 * <tr><td>C</td><td>v1 ^= v0</td><td>A, B</td></tr>
 * <tr><td>D</td><td>v0 = ROTL(v0, 32)</td><td>C</td></tr>
 * <tr><td>E</td><td>v2 += v3</td><td>-</td></tr>
 * <tr><td>F</td><td>v3 = ROTL(v3, 16)</td><td>E</td></tr>
 * <tr><td>G</td><td>v3 ^= v2</td><td>E, F</td></tr>
 * <tr><td>H</td><td>v0 += v3</td><td>D, G</td></tr>
 * <tr><td>I</td><td>v3 = ROTL(v3, 21)</td><td>H</td></tr>
 * <tr><td>J</td><td>v3 ^= v0</td><td>H, I</td></tr>
 * <tr><td>K</td><td>v2 += v1</td><td>C, G</td></tr>
 * <tr><td>L</td><td>v1 = ROTL(v1, 17)</td><td>K</td></tr>
 * <tr><td>M</td><td>v1 ^= v2</td><td>K, L</td></tr>
 * <tr><td>N</td><td>v2 = ROTL(v2, 32)</td><td>M</td></tr>
 * </tbody>
 * </table>
 * <p>
 * To know details about SipHash, see
 * "a fast short-input PRF" https://www.131002.net/siphash/
 * <p>
 * SIPROUND is defined in siphash24.c that can be downloaded from the above
 * site.  Following license notice is subject to change based on the licensing
 * policy of siphash24.c.
 * <p>
 * I2P mods: add off/len version
 * <p>
 * For constant keys see net.i2p.util.SipHash.
 *
 * @since 0.9.5, Moved to net.i2p.crypto and public since 0.9.27
 */
public final class SipHashInline {

    /**
     * <p>Static class, no instances.
     *
     * @since 0.9.27
     */
    private SipHashInline() {}

    /**
     * <p>Hash the whole of {@code data} with SipHash-2-4 under a 16 byte key split
     * across two longs.
     *
     * @param k0 the first 8 bytes of the key
     * @param k1 the last 8 bytes of the key
     * @param data the bytes to hash
     * @return the 64-bit SipHash-2-4 output
     */
    public static long hash24(long k0, long k1, byte[] data) {
        return hash24(k0, k1, data, 0, data.length);
    }

    /**
     * <p>Hash a slice of {@code data} with SipHash-2-4 under a 16 byte key split
     * across two longs. Bytes outside the slice are ignored, so a message may be
     * hashed in place without copying it.
     *
     * @param k0 the first 8 bytes of the key
     * @param k1 the last 8 bytes of the key
     * @param data the buffer holding the message
     * @param off index of the first message byte to absorb
     * @param len number of message bytes to absorb starting at off
     * @return the 64-bit SipHash-2-4 output
     */
    public static long hash24(long k0, long k1, byte[] data, int off, int len) {
        long v0 = 0x736f6d6570736575L ^ k0;
        long v1 = 0x646f72616e646f6dL ^ k1;
        long v2 = 0x6c7967656e657261L ^ k0;
        long v3 = 0x7465646279746573L ^ k1;
        long m;
        int last = off + (len / 8 * 8);
        int i = off;

        // processing 8 bytes blocks in data
        while (i < last) {
            // pack a block to long, as LE 8 bytes
            m = ((((long) data[i++]) & 0xff))
                    | ((((long) data[i++]) & 0xff) << 8)
                    | ((((long) data[i++]) & 0xff) << 16)
                    | ((((long) data[i++]) & 0xff) << 24)
                    | ((((long) data[i++]) & 0xff) << 32)
                    | ((((long) data[i++]) & 0xff) << 40)
                    | ((((long) data[i++]) & 0xff) << 48)
                    | ((((long) data[i++]) & 0xff) << 56);
            v3 ^= m;

            /* SIPROUND, hand reordered. The steps are labelled A through N in the
             * class javadoc, which gives the operation for each, what it waits
             * for, and the two chains that can run side by side. Written here in
             * an order that keeps both chains issuing instructions: A E B F C G D
             * K H L I M J N.
             */

            v0 += v1;
            v2 += v3;
            v1 = (v1 << 13) | v1 >>> 51;
            v3 = (v3 << 16) | v3 >>> 48;
            v1 ^= v0;
            v3 ^= v2;
            v0 = (v0 << 32) | v0 >>> 32;
            v2 += v1;
            v0 += v3;
            v1 = (v1 << 17) | v1 >>> 47;
            v3 = (v3 << 21) | v3 >>> 43;
            v1 ^= v2;
            v3 ^= v0;
            v2 = (v2 << 32) | v2 >>> 32;
            v0 += v1;
            v2 += v3;
            v1 = (v1 << 13) | v1 >>> 51;
            v3 = (v3 << 16) | v3 >>> 48;
            v1 ^= v0;
            v3 ^= v2;
            v0 = (v0 << 32) | v0 >>> 32;
            v2 += v1;
            v0 += v3;
            v1 = (v1 << 17) | v1 >>> 47;
            v3 = (v3 << 21) | v3 >>> 43;
            v1 ^= v2;
            v3 ^= v0;
            v2 = (v2 << 32) | v2 >>> 32;
            v0 ^= m;
        }

        // packing the last block to long, as LE 0-7 bytes + the length in the top byte
        m = 0;
        for (i = off + len - 1; i >= last; --i) {
            m <<= 8;
            m |=  (data[i] & 0xff);
        }
        m |= (long) len << 56;
        v3 ^= m;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        v0 ^= m;

        // finishing...
        v2 ^= 0xff;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        v0 += v1;
        v2 += v3;
        v1 = (v1 << 13) | v1 >>> 51;
        v3 = (v3 << 16) | v3 >>> 48;
        v1 ^= v0;
        v3 ^= v2;
        v0 = (v0 << 32) | v0 >>> 32;
        v2 += v1;
        v0 += v3;
        v1 = (v1 << 17) | v1 >>> 47;
        v3 = (v3 << 21) | v3 >>> 43;
        v1 ^= v2;
        v3 ^= v0;
        v2 = (v2 << 32) | v2 >>> 32;
        return v0 ^ v1 ^ v2 ^ v3;
    }

    /**
     * <p>Test vectors from https://www.131002.net/siphash/siphash.pdf
     */

}
