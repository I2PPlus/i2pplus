package net.i2p.router.sybil;

import java.math.BigInteger;
import net.i2p.data.router.RouterInfo;

/**
 * <p>A pair of routers and the distance between them.
 *
 * @since 0.9.38 moved from SybilRenderer
 */
public class Pair implements Comparable<Pair> {
    /**
     * <p>First router.
     */
    public final RouterInfo r1;
    /**
     * <p>Second router.
     */
    public final RouterInfo r2;
    /**
     * <p>Distance between the routers.
     */
    public final BigInteger dist;

    /**
     * <p>Holds the two routers and their Kademlia distance.
     *
     * @param ri1 the first router of the pair
     * @param ri2 the second router of the pair
     * @param distance the Kademlia distance between the two routers
     */
    public Pair(RouterInfo ri1, RouterInfo ri2, BigInteger distance) {
        r1 = ri1; r2 = ri2; dist = distance;
    }

    /**
     * <p>Compare this pair's distance to another pair's.
     */
    public int compareTo(Pair p) {
        return this.dist.compareTo(p.dist);
    }

    /**
     * <p>Whether this pair equals the given object.
     */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Pair)) return false;
        Pair p = (Pair) o;
        return r1.equals(p.r1) && r2.equals(p.r2) && dist.equals(p.dist);
    }

    /**
     * <p>Hash code for this pair.
     *
     * @return whether h code is present
     */
    @Override
    public int hashCode() {
        int result = r1.hashCode();
        result = 31 * result + r2.hashCode();
        result = 31 * result + dist.hashCode();
        return result;
    }
}
