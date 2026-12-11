package net.i2p.router.web.helpers;

import java.io.Serializable;
import java.util.Comparator;
import net.i2p.data.Hash;
import net.i2p.data.router.RouterInfo;

/**
 * <p>Sorts in true binary order, not Base64 string order.
 * A-Z a-z 0-9 -~.
 *
 * @since 0.9.64
 */
class RouterInfoComparator implements Comparator<RouterInfo>, Serializable {
     /** <p>Pinned for serialized-form compatibility. */
     private static final long serialVersionUID = 1;
     /**
      * <p>Shared stateless instance; this comparator holds no state.
      */
     public static final RouterInfoComparator _instance = new RouterInfoComparator();

     /**
      * <p>The comparator reads nothing but the two addresses it is handed, so a bare
      * instance behaves exactly like the _instance singleton.
      */
     RouterInfoComparator() {}

     /**
      * <p>Thread safe, no state.
      * @return the shared stateless comparator instance
      */
     public static RouterInfoComparator getInstance() { return _instance; }

     /**
      * <p>Compare two RouterInfos by their hash.
      *
      * @param l non-null
      * @param r non-null
      */
    @Override
    public int compare(RouterInfo l, RouterInfo r) {
        Hash lh = l.getIdentity().getHash();
        Hash rh = r.getIdentity().getHash();
        return HashComparator.comp(lh, rh);
    }

     /**
      * <p>Static comparison of two RouterInfos by their hash.
      *
      * @param l non-null
      * @param r non-null
      * @return negative, zero or positive as the first RouterInfo's identity hash sorts
      *         before, equal to, or after the second
      */
    public static int comp(RouterInfo l, RouterInfo r) {
        Hash lh = l.getIdentity().getHash();
        Hash rh = r.getIdentity().getHash();
        return HashComparator.comp(lh, rh);
    }
}
