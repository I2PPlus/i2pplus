package net.i2p.router.tunnel.pool;

import junit.framework.TestCase;

import net.i2p.I2PAppContext;
import net.i2p.crypto.EncType;
import net.i2p.crypto.KeyPair;
import net.i2p.data.Base64;
import net.i2p.data.DataHelper;
import net.i2p.data.EmptyProperties;
import net.i2p.data.Hash;
import net.i2p.data.PrivateKey;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPrivateKey;
import net.i2p.data.SigningPublicKey;
import net.i2p.data.TunnelId;
import net.i2p.data.i2np.BuildRequestRecord;
import net.i2p.data.i2np.BuildResponseRecord;
import net.i2p.data.i2np.EncryptedBuildRecord;
import net.i2p.data.i2np.I2NPMessage;
import net.i2p.data.i2np.I2NPMessageHandler;
import net.i2p.data.i2np.OutboundTunnelBuildReplyMessage;
import net.i2p.data.i2np.ShortTunnelBuildMessage;
import net.i2p.data.i2np.ShortTunnelBuildReplyMessage;
import net.i2p.data.i2np.TunnelBuildMessage;
import net.i2p.data.i2np.TunnelBuildReplyMessage;
import net.i2p.router.Router;
import net.i2p.router.RouterContext;
import net.i2p.router.RouterTestHelper;
import net.i2p.router.tunnel.HopConfig;
import net.i2p.router.tunnel.TCConfig;
import net.i2p.router.tunnel.TunnelCreatorConfig;
import net.i2p.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * <p>Creates an encrypted TunnelBuildMessage, decrypts its layers as they would be
 * during transmission, injects replies, then handles the TunnelBuildReplyMessage by
 * unwrapping the reply encryption and reading the replies.
 *
 * <p>Runs all six build types: outbound and inbound, each in ElGamal, ECIES and
 * short-ECIES form.
 */
public class BuildMessageTest extends TestCase {
    /** <p>Identity hash of each hop, in tunnel order.</p> */
    private Hash _peers[];
    /** <p>Private key of each hop, matching {@link #_peers}.</p> */
    private PrivateKey _privKeys[];
    /** <p>Public key of each hop, matching {@link #_peers}.</p> */
    private PublicKey _pubKeys[];
    /** <p>Router the reply is addressed to, carried in every build record.</p> */
    private Hash _replyRouter;
    /** <p>Tunnel id the reply is addressed to, carried in every build record.</p> */
    private long _replyTunnel;

    /** <p>A build-message test needs no state of its own before a run.</p> */
    public BuildMessageTest() {}

    /**
     * <p>Builds, layers, decrypts and replies to a tunnel build message of each of
     * the six build types, and asserts every peer agreed to the tunnel.
     */
    public void testBuildMessage() {
        // Absolute config path - the no-arg constructor would write
        // router.config into the working directory, i.e. the source tree.
        Router router = new Router(RouterTestHelper.routerConfig());
        RouterContext ctx = router.getContext();
        ctx.initAll();
        for (int i = 1; i <= 6; i++) {
            x_testBuildMessage(ctx, i);
        }
    }

    /**
     * <p>Test building a message of the given type.
     *
     * @param ctx the router context supplying the key generator and the log
     * @param testType outbound: 1=ElG; 2=ECIES; 3=ECIES short; inbound: 4-6
     */
    private void x_testBuildMessage(RouterContext ctx, int testType) {
        Log log = ctx.logManager().getLog(getClass());
        if (log.shouldDebug())
            log.debug(Log.packRow("Build message test starting -> Encrypting the records",
                                  "Build: " + typeName(testType)));
        // set our keys to avoid NPE
        KeyPair kpr = ctx.keyGenerator().generatePKIKeys((testType == 1 || testType == 4) ? EncType.ELGAMAL_2048 : EncType.ECIES_X25519);
        PublicKey k1 = kpr.getPublic();
        PrivateKey k2 = kpr.getPrivate();
        Object[] kp = ctx.keyGenerator().generateSigningKeypair();
        SigningPublicKey k3 = (SigningPublicKey) kp[0];
        SigningPrivateKey k4 = (SigningPrivateKey) kp[1];
        ctx.keyManager().setKeys(k1, k2, k3, k4);

        List<Integer> order = pickOrder();
        TunnelCreatorConfig cfg = createConfig(ctx, testType);
        _replyRouter = new Hash();
        byte h[] = new byte[Hash.HASH_LENGTH];
        Arrays.fill(h, (byte) 0xFF);
        _replyRouter.setData(h);
        _replyTunnel = 42;

        // populate and encrypt the message
        TunnelBuildMessage msg;
        if (testType == 3 || testType == 6) {
            msg = new ShortTunnelBuildMessage(ctx, TunnelBuildMessage.MAX_RECORD_COUNT);
        } else {
            msg = new TunnelBuildMessage(ctx);
        }
        int end = cfg.getLength();
        if (testType > 3) end--;
        for (int i = 0; i < order.size(); i++) {
            int hop = order.get(i).intValue();
            PublicKey key = null;
            if (hop < end) key = _pubKeys[hop];
            BuildMessageGenerator.createRecord(i, hop, msg, cfg, _replyRouter, _replyTunnel, ctx, key, EmptyProperties.INSTANCE);
        }
        BuildMessageGenerator.layeredEncrypt(ctx, msg, cfg, order);

        if (log.shouldDebug())
            log.debug(Log.packRow("Build message fully encrypted -> Read back for the reply",
                                  cfg.toStringFull()));

        if (testType == 3 || testType == 6) {
            // test read/write for new messages
            byte[] data = msg.toByteArray();
            try {
                I2NPMessage msg2 = (new I2NPMessageHandler(ctx)).readMessage(data);
                msg = (TunnelBuildMessage) msg2;
            } catch (Exception e) {
                log.error("Tunnel build message could not be read back -> The test fails", e);
                assertTrue(e.toString(), false);
            }
        }
        // now msg is fully encrypted, so lets go through the hops, decrypting and replying
        // as necessary

        BuildMessageProcessor proc = new BuildMessageProcessor(ctx);
        // skip cfg(0) which is the gateway (us) for outbound
        // skip cfg(end) which is the endpoint (us) for inbound
        int start = testType > 3 ? 0 : 1;
        for (int i = start; i < end; i++) {
            // this not only decrypts the current hop's record, but encrypts the other records
            // with the reply key
            BuildRequestRecord req = proc.decrypt(msg, _peers[i], _privKeys[i]);
            // If false, no records matched the _peers[i], or the decryption failed
            assertTrue("foo @ " + i, req != null);
            long ourId = req.readReceiveTunnelId();
            long nextId = req.readNextTunnelId();
            Hash nextPeer = req.readNextIdentity();
            boolean isInGW = req.readIsInboundGateway();
            boolean isOutEnd = req.readIsOutboundEndpoint();
            long time = req.readRequestTime();
            long now = (ctx.clock().now() / (60L * 60L * 1000L)) * (60 * 60 * 1000);
            int ourSlot = -1;
            for (int j = 0; j < TunnelBuildMessage.MAX_RECORD_COUNT; j++) {
                if (msg.getRecord(j) == null) {
                    ourSlot = j;
                    break;
                }
            }

            EncryptedBuildRecord reply;
            if (testType == 1 || testType == 4) {
                reply = BuildResponseRecord.create(ctx, 0, req.readReplyKey(), req.readReplyIV(), i);
            } else if (testType == 2 || testType == 5) {
                reply = BuildResponseRecord.create(ctx, 0, req.getChaChaReplyKey(), req.getChaChaReplyAD(), EmptyProperties.INSTANCE);
            } else {
                reply = BuildResponseRecord.createShort(ctx, 0, req.getChaChaReplyKey(), req.getChaChaReplyAD(), EmptyProperties.INSTANCE, ourSlot);
            }
            msg.setRecord(ourSlot, reply);

            if (testType == 1 || testType == 4) {
                if (log.shouldDebug())
                    log.debug(Log.packRow("Build record read at this hop -> Decrypting with ElGamal",
                                          "Slot: " + ourSlot,
                                          "Hop: " + i,
                                          "Router: " + routerHash(_peers[i]),
                                          "Receives on: " + ourId,
                                          "Sends to: " + nextId,
                                          "Reply key: " + Log.bounded(Base64.encode(req.readReplyKey().getData()),
                                                                      Log.segmentBudget("Reply key: ")),
                                          "Reply IV: " + Base64.encode(req.readReplyIV()),
                                          "Next router: " + routerHash(nextPeer),
                                          "Inbound gateway: " + isInGW,
                                          "Outbound endpoint: " + isOutEnd,
                                          "Request time skew: " + DataHelper.formatDuration(now - time)));
            } else if (testType == 2 || testType == 5) {
                if (log.shouldDebug())
                    log.debug(Log.packRow("Build record read at this hop -> Decrypting with ECIES",
                                          "Slot: " + ourSlot,
                                          "Hop: " + i,
                                          "Router: " + routerHash(_peers[i]),
                                          "Receives on: " + ourId,
                                          "Sends to: " + nextId,
                                          "Reply key: " + Log.bounded(Base64.encode(req.readReplyKey().getData()),
                                                                      Log.segmentBudget("Reply key: ")),
                                          "ChaCha key: " + Log.bounded(
                                                  Base64.encode(req.getChaChaReplyKey().getData()),
                                                  Log.segmentBudget("ChaCha key: ")),
                                          "ChaCha AD: " + Base64.encode(req.getChaChaReplyAD()),
                                          "Next router: " + routerHash(nextPeer),
                                          "Inbound gateway: " + isInGW,
                                          "Outbound endpoint: " + isOutEnd,
                                          "Request time skew: " + DataHelper.formatDuration(now - time)));
            } else {
                if (log.shouldDebug())
                    log.debug(Log.packRow("Build record read at this hop -> Decrypting with short ECIES",
                                          "Slot: " + ourSlot,
                                          "Hop: " + i,
                                          "Router: " + routerHash(_peers[i]),
                                          "Receives on: " + ourId,
                                          "Sends to: " + nextId,
                                          "ChaCha key: " + Log.bounded(
                                                  Base64.encode(req.getChaChaReplyKey().getData()),
                                                  Log.segmentBudget("ChaCha key: ")),
                                          "ChaCha AD: " + Base64.encode(req.getChaChaReplyAD()),
                                          "Next router: " + routerHash(nextPeer),
                                          "Inbound gateway: " + isInGW,
                                          "Outbound endpoint: " + isOutEnd,
                                          "Request time skew: " + DataHelper.formatDuration(now - time)));
            }
        }

        if (log.shouldDebug())
            log.debug("All hops traversed -> Replies gathered for every record");

        // now all of the replies are populated, toss 'em into a reply message and handle it
        TunnelBuildReplyMessage reply;
        if (testType == 3) {
            OutboundTunnelBuildReplyMessage otbrm = new OutboundTunnelBuildReplyMessage(ctx, TunnelBuildMessage.MAX_RECORD_COUNT);
            for (int i = 0; i < TunnelBuildMessage.MAX_RECORD_COUNT; i++) {
                otbrm.setRecord(i, msg.getRecord(i));
            }
            // test read/write
            byte[] data = otbrm.toByteArray();
            try {
                I2NPMessage msg2 = (new I2NPMessageHandler(ctx)).readMessage(data);
                reply = (OutboundTunnelBuildReplyMessage) msg2;
            } catch (Exception e) {
                reply = null;
                log.error("Tunnel build reply message could not be read back -> The test fails", e);
                assertTrue(e.toString(), false);
            }
        } else {
            if (testType == 6) reply = new ShortTunnelBuildReplyMessage(ctx, TunnelBuildMessage.MAX_RECORD_COUNT);
            else reply = new TunnelBuildReplyMessage(ctx);
            for (int i = 0; i < TunnelBuildMessage.MAX_RECORD_COUNT; i++) {
                reply.setRecord(i, msg.getRecord(i));
            }
        }

        BuildReplyHandler.Result statuses[] = (new BuildReplyHandler(ctx)).decrypt(reply, cfg, order);
        if (statuses == null) throw new RuntimeException("bar");
        boolean allAgree = true;
        for (int i = 1; i < cfg.getLength(); i++) {
            Hash peer = cfg.getPeer(i);
            int record = order.get(i).intValue();
            if (statuses[record].code != 0) allAgree = false;
        }

        if (log.shouldDebug())
            log.debug(Log.packRow("Build message test complete -> "
                                  + (allAgree ? "All peers agreed" : "A peer disagreed"),
                                  "Build: " + typeName(testType)));
        assertTrue("All peers agree", allAgree);
    }

    /**
     * <p>What a build type number builds, for a row that has to say more than the
     * number.
     *
     * @param testType the build type: 1-3 outbound and 4-6 inbound, each in
     *                 ElGamal, ECIES and short-ECIES form
     * @return the build in words, never null
     */
    private static String typeName(int testType) {
        String direction = testType > 3 ? "inbound" : "outbound";
        switch (testType > 3 ? testType - 3 : testType) {
        case 1:
            return direction + " ElGamal";
        case 2:
            return direction + " ECIES";
        case 3:
            return direction + " short ECIES";
        default:
            return "unknown build type " + testType;
        }
    }

    /**
     * <p>Six characters of a router's hash in the bracketed form the console links,
     * so a peer named in a test row is a link instead of 44 characters of base64
     * nobody compares by eye.
     *
     * @param hash the router's identity hash, not null
     * @return the bracketed six-character form, never null
     */
    private static String routerHash(Hash hash) {
        return '[' + hash.toBase64().substring(0, 6) + ']';
    }

    private static final List<Integer> pickOrder() {
        // pseudorandom, yet consistent (so we can be repeatable)
        // slot -> hop
        // build slots for hops 1-3 are 4,0,5
        List<Integer> rv = new ArrayList<Integer>(8);
        rv.add(Integer.valueOf(2));
        rv.add(Integer.valueOf(4));
        rv.add(Integer.valueOf(6));
        rv.add(Integer.valueOf(0));
        rv.add(Integer.valueOf(1));
        rv.add(Integer.valueOf(3));
        rv.add(Integer.valueOf(5));
        rv.add(Integer.valueOf(7));
        return rv;
    }

    private TunnelCreatorConfig createConfig(I2PAppContext ctx, int testType) {
        boolean isInbound = testType > 3;
        if (isInbound) testType -= 3;
        return createConfig(ctx, testType, isInbound);
    }

    /**
     * <p>This creates a 3-hop (4 entries in the config) tunnel.
     * The first entry in the outbound config is the gateway (us),
     * and is mostly ignored.
     * Ditto last entry in inbound config.
     *
     * @param ctx the router context supplying the key generator and clock
     * @param testType 1 selects ElGamal-2048 hop keys, any other value ECIES
     *                 X25519; 3 and 6 leave the per-hop keys unset
     * @param isInbound true to build an inbound tunnel config, false for an
     *                  outbound one
     * @return a 4-entry config with peers, keys and tunnel ids filled in
     */
    private TunnelCreatorConfig createConfig(I2PAppContext ctx, int testType, boolean isInbound) {
        _peers = new Hash[4];
        _pubKeys = new PublicKey[_peers.length];
        _privKeys = new PrivateKey[_peers.length];
        for (int i = 0; i < _peers.length; i++) {
            byte buf[] = new byte[Hash.HASH_LENGTH];
            Arrays.fill(buf, (byte) i); // consistent for repeatability
            Hash h = new Hash(buf);
            _peers[i] = h;
            KeyPair kp = ctx.keyGenerator().generatePKIKeys(testType == 1 ? EncType.ELGAMAL_2048 : EncType.ECIES_X25519);
            _pubKeys[i] = kp.getPublic();
            _privKeys[i] = kp.getPrivate();
        }

        TunnelCreatorConfig cfg = new TCConfig((RouterContext) ctx, _peers.length, isInbound);
        long now = ctx.clock().now();
        // peers[] is ordered gateway first (unlike in production code)
        for (int i = 0; i < _peers.length; i++) {
            cfg.setPeer(i, _peers[i]);
            HopConfig hop = cfg.getConfig(i);
            hop.setCreation(now);
            hop.setExpiration(now + 10 * 60 * 1000);
            if (testType != 3 && testType != 6) {
                hop.setIVKey(ctx.keyGenerator().generateSessionKey());
                hop.setLayerKey(ctx.keyGenerator().generateSessionKey());
                byte iv[] = new byte[BuildRequestRecord.IV_SIZE];
                Arrays.fill(iv, (byte) i); // consistent for repeatability
                cfg.setAESReplyKeys(i, ctx.keyGenerator().generateSessionKey(), iv);
            }
            hop.setReceiveTunnelId(new TunnelId(i + 1));
            if (i != _peers.length - 1) {
                hop.setSendTo(_peers[i + 1]);
                hop.setSendTunnelId(new TunnelId(i + 2));
            }
        }
        return cfg;
    }
}
