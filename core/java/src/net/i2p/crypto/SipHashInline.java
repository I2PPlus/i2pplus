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
 * To know details about SipHash, see;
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

            /* SIPROUND wih hand reordering
             * F: v3=ROTL(v3,16);
             * G: v3 ^= v2;
             * H: v0 += v3;
             * I: v3=ROTL(v3,21);
             * J: v3 ^= v0;
             * K: v2 += v1;
             * L: v1=ROTL(v1,17);
             * M: v1 ^= v2;
             * N: v2=ROTL(v2,32);
             *
             * Each dependency:
             * B -> A
             * C -> A, B
             * D -> C
             * F -> E
             * G -> E, F
             * H -> D, G
             * I -> H
             * J -> H, I
             * K -> C, G
             * L -> K
             * M -> K, L
             * N -> M
             *
             * Dependency graph:
             * D -> C -> B -> A
             * G -> F -> E
             * J -> I -> H -> D, G
             * N -> M -> L -> K -> C, G
             *
             * Resulting parallel friendly execution order:
             * -> ABCDHIJ
             * -> EFGKLMN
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
