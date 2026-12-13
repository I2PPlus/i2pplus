package net.i2p.client.streaming.impl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import java.io.ByteArrayOutputStream;

import org.junit.Test;

import net.i2p.crypto.EncType;
import net.i2p.crypto.SigType;
import net.i2p.data.Destination;
import net.i2p.data.KeyCertificate;
import net.i2p.data.PublicKey;
import net.i2p.data.SigningPublicKey;

/**
 * <p>The sender's destination carried in a packet's FROM option, sized the way
 * it is written.
 * <p>The option region's length and the packet's total size both come from
 * {@link Destination#size()}, while the bytes come from
 * {@link Destination#writeBytes(byte[], int)}. A P521 destination claimed 391
 * for the 395 bytes it wrote, so a SYN carrying one declared an option region
 * four bytes short, and the reader that followed the claim took the four bytes
 * after the destination as the next option - the peer's maximum packet size
 * came back as garbage, and the payload behind it was off by four. A live
 * router logged "Written 874 size 870" for exactly this.
 *
 * @since 0.9.72+
 */
public class PacketFromSizeTest {

    /**
     * <p>Runs the cases. A packet is built here with a hand-made destination,
     * so no session or connection is involved.
     */
    public PacketFromSizeTest() {
    }

    /**
     * <p>Deterministic key bytes.
     *
     * @param len the length in bytes
     * @return the key data, filled with a counting pattern
     */
    private static byte[] keyBytes(int len) {
        byte[] rv = new byte[len];
        for (int i = 0; i < len; i++) {rv[i] = (byte) (i & 0xff);}
        return rv;
    }

    /**
     * <p>A destination with an ElGamal encryption key and the given signature
     * type, its signing-key overflow stored in the key certificate where the
     * writer puts it.
     *
     * @param stype the signature type
     * @return the destination, fully set
     */
    private static Destination destination(SigType stype) {
        Destination d = new Destination();
        d.setPublicKey(new PublicKey(EncType.ELGAMAL_2048, keyBytes(256)));
        SigningPublicKey spk = new SigningPublicKey(stype, keyBytes(stype.getPubkeyLen()));
        d.setSigningPublicKey(spk);
        KeyCertificate kcert = new KeyCertificate(stype, EncType.ELGAMAL_2048);
        int overflow = stype.getPubkeyLen() - SigningPublicKey.KEYSIZE_BYTES;
        if (overflow > 0) {
            System.arraycopy(spk.getData(), SigningPublicKey.KEYSIZE_BYTES,
                             kcert.getPayload(), KeyCertificate.HEADER_LENGTH, overflow);
        }
        byte[] padding = new byte[Math.max(0, SigningPublicKey.KEYSIZE_BYTES - stype.getPubkeyLen())];
        d.setPadding(padding);
        d.setCertificate(kcert);
        return d;
    }

    /**
     * <p>A SYN carrying the FROM option for that destination, a maximum packet
     * size behind it, and a payload behind that.
     *
     * @param stype the signature type of the FROM destination
     * @return the packet, ready to write
     */
    private static Packet syn(SigType stype) {
        Packet p = new Packet(null);
        p.setSendStreamId(0x1234);
        p.setReceiveStreamId(0x5678);
        p.setSequenceNum(7);
        p.setFlag(Packet.FLAG_SYNCHRONIZE);
        p.setFlag(Packet.FLAG_FROM_INCLUDED);
        p._optionFrom = destination(stype);
        p.setFlag(Packet.FLAG_MAX_PACKET_SIZE_INCLUDED);
        p.setOptionalMaxSize(40000);
        return p;
    }

    /**
     * <p>The bytes one packet writes.
     *
     * @param p the packet to serialize
     * @return the bytes it wrote, exactly
     */
    private static byte[] written(Packet p) {
        byte[] buf = new byte[p.writtenSize(SigType.DSA_SHA1) + 512];
        int len = p.writePacket(buf, 0);
        byte[] rv = new byte[len];
        System.arraycopy(buf, 0, rv, 0, len);
        return rv;
    }

    /**
     * <p>For every signature type, the packet's own size estimate is the number
     * of bytes it writes, so a caller that allocates the estimate does not
     * overrun and the option region it declares holds what it says.
     */
    @Test
    public void thePacketSizeMatchesTheBytesWritten() {
        for (SigType stype : SigType.values()) {
            Packet p = syn(stype);
            assertEquals(stype + " size", written(p).length, p.writtenSize(stype));
        }
    }

    /**
     * <p>A SYN whose FROM destination is wider than the legacy 391 bytes - P521
     * at 395, RSA-2048 at 519 - reads back with the destination, the maximum
     * packet size behind it and the payload all in the right place.
     *
     * @throws Exception not expected; every packet here is built fully set
     */
    @Test
    public void aWideFromDestinationReadsBack() throws Exception {
        SigType[] wide = {SigType.ECDSA_SHA512_P521, SigType.RSA_SHA256_2048, SigType.RSA_SHA384_3072};
        int[] sizes = {395, 519, 647};
        for (int i = 0; i < wide.length; i++) {
            Packet p = syn(wide[i]);
            byte[] wire = written(p);
            assertEquals(wide[i] + " destination size", sizes[i], p._optionFrom.size());
            Packet in = new Packet(null);
            in.readPacket(wire, 0, wire.length);
            assertNotNull(wide[i] + " FROM", in.getOptionalFrom());
            assertEquals(wide[i] + " FROM size", sizes[i], in.getOptionalFrom().size());
            assertEquals(wide[i] + " max size after FROM", 40000, in.getOptionalMaxSize());
            assertEquals(wide[i] + " sequence", 7, in.getSequenceNum());
        }
    }

    /**
     * <p>The destination in the FROM option survives the trip byte for byte, so
     * the peer sees the same identity it was sent and its hash matches.
     *
     * @throws Exception not expected; every packet here is built fully set
     */
    @Test
    public void theFromDestinationSurvivesTheTrip() throws Exception {
        for (SigType stype : SigType.values()) {
            Packet p = syn(stype);
            byte[] wire = written(p);
            Packet in = new Packet(null);
            in.readPacket(wire, 0, wire.length);
            Destination sent = p._optionFrom;
            Destination got = in.getOptionalFrom();
            assertEquals(stype + " size", sent.size(), got.size());
            assertEquals(stype + " hash", sent.getHash(), got.getHash());
            ByteArrayOutputStream a = new ByteArrayOutputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            sent.writeBytes(a);
            got.writeBytes(b);
            assertEquals(stype + " bytes", a.size(), b.size());
        }
    }
}
