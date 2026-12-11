/* PeerListener - Interface for listening to peer events.
   Copyright (C) 2003 Mark J. Wielaard
   This file is part of Snark.
   Licensed under the GPL version 2 or later.
*/

package org.klomp.snark;

import java.util.List;
import java.util.Set;
import net.i2p.data.ByteArray;
import net.i2p.data.Hash;
import org.klomp.snark.comments.Comment;

/** <p>Listener for Peer events. */
interface PeerListener {
    /**
     * <p>Called when the connection to the peer has started and the handshake was successful.
     *
     * @param peer the Peer that just got connected.
     */
    void connected(Peer peer);

    /**
     * <p>Called when the connection to the peer was terminated or the connection handshake failed.
     *
     * @param peer the Peer that just got disconnected.
     */
    void disconnected(Peer peer);

    /**
     * <p>Called when a choke message is received.
     *
     * @param peer the Peer that got the message.
     * @param choke true when the peer got a choke message, false when the peer got an unchoke
     *              message.
     */
    void gotChoke(Peer peer, boolean choke);

    /**
     * <p>Called when an interested message is received.
     *
     * @param peer the Peer that got the message.
     * @param interest true when the peer got a interested message, false when the peer got an
     *                 uninterested message.
     */
    void gotInterest(Peer peer, boolean interest);

    /**
     * <p>
     * Called when a have piece message is received. If the method returns true and the peer has not
     * yet received a interested message or we indicated earlier to be not interested then an
     * interested message will be send.
     *
     * @param peer the Peer that got the message.
     * @param piece the piece number that the per just got.
     * @return true when it is a piece that we want, false if the piece is already known.
     */
    boolean gotHave(Peer peer, int piece);

    /**
     * <p>Called when a bitmap message is received. If this method returns true a interested message
     * will be send back to the peer.
     *
     * @param peer the Peer that got the message.
     * @param bitfield a BitField containing the pieces that the other side has.
     * @return true when the BitField contains pieces we want, false if the piece is already known.
     */
    boolean gotBitField(Peer peer, BitField bitfield);

    /**
     * <p>
     * Called when a piece is received from the peer. The piece must be requested by {@code Peer.request()}
     * first. Returning false means the peer provided a corrupted piece, so the caller clears its
     * claim to that piece and stops requesting it from that peer; the connection is kept.
     *
     * <p>The implementation may verify and store the piece on another thread, in which case it
     * returns true here and clears the peer's claim through {@link PeerState#clearHave(int)} when
     * the hash check later fails.
     *
     * @param peer the Peer that got the piece.
     * @param piece the piece received.
     * @return true when the bytes represent the piece, false otherwise.
     */
    boolean gotPiece(Peer peer, PartialPiece piece);

    /**
     * <p>
     * Called when the peer wants (part of) a piece from us. Only called when the peer is not choked
     * by us (<code>peer.choke(false)</code> was called).
     *
     * @param peer the Peer that wants the piece.
     * @param piece the piece number requested.
     * @param off byte offset into the piece.
     * @param len length of the chunk requested.
     * @return a byte array containing the piece or null when the piece is not available (which is a
     *         protocol error).
     */
    ByteArray gotRequest(Peer peer, int piece, int off, int len);

    /**
     * <p>Called when we are downloading from the peer and may need to ask for a new piece. Returns
     * true if wantPiece() or getPartialPiece() would return a piece.
     *
     * @param peer the Peer that will be asked to provide the piece.
     * @param bitfield a BitField containing the pieces that the other side has.
     * @return if we want any of what the peer has
     * @since 0.8.2
     */
    boolean needPiece(Peer peer, BitField bitfield);

    /**
     * <p>
     * Called when the peer has disconnected and the peer task may have a partially downloaded piece
     * that the PeerCoordinator can save.
     *
     * @param peer the peer that just disconnected
     * @param pcs the still-outstanding piece requests whose partial data can be salvaged
     * @since 0.8.2
     */
    void savePartialPieces(Peer peer, List<Request> pcs);

    /**
     * <p>Called when a peer has connected and there may be a partially downloaded piece that the
     * coordinatorator can give the peer task.
     *
     * @param peer the peer that just connected
     * @param havePieces the have-pieces bitmask for the peer
     * @return request (contains the partial data and valid length)
     * @since 0.8.2
     */
    PartialPiece getPartialPiece(Peer peer, BitField havePieces);

    /**
     * <p>Called when a peer has connected and there may be a partially downloaded piece that the
     * coordinator can give the peer task. May be called while the peer chokes us, to request a
     * BEP 6 allowed fast piece.
     *
     * @param peer the peer that just connected
     * @param havePieces the have-pieces bitmask for the peer
     * @param allowed the pieces servable while choked, or null for no restriction
     * @return request (contains the partial data and valid length)
     * @since 0.9.71+
     */
    PartialPiece getPartialPiece(Peer peer, BitField havePieces, Set<Integer> allowed);

    /**
     * <p>Called when the peer suggests a specific piece via a BEP 6 suggest message. Returns a
     * PartialPiece for that piece if we want it and it is not already being fetched from another
     * peer, null otherwise.
     *
     * @param peer the Peer that got the message.
     * @param piece the suggested piece number
     * @return request (contains the partial data and valid length), or null if not wanted
     * @since 0.9.71+
     */
    PartialPiece getPartialPiece(Peer peer, int piece);

    /**
     * <p>Called when an extension message is received.
     *
     * @param peer the Peer that got the message.
     * @param id the message ID
     * @param bs the message payload
     * @since 0.8.4
     */
    void gotExtension(Peer peer, int id, byte[] bs);

    /**
     * <p>Called when a DHT port message is received.
     *
     * @param peer the Peer that got the message.
     * @param port the query port
     * @param rport the response port
     * @since 0.8.4
     */
    void gotPort(Peer peer, int port, int rport);

    /**
     * <p>Called when peers are received via PEX.
     *
     * @param peer the Peer that got the message.
     * @param pIDList the peer IDs (dest hashes)
     * @since 0.8.4
     */
    void gotPeers(Peer peer, List<PeerID> pIDList);

    /**
     * <p>Retrieves the shared torrent utility.
     *
     * @return the shared {@link I2PSnarkUtil} for this torrent, used to reach
     *         the context and the peer banning and comment settings
     * @since 0.9.2
     */
    public I2PSnarkUtil getUtil();

    /**
     * <p>Called when comments are requested via ut_comment.
     *
     * @param peer the Peer that got the message.
     * @param num the number of comments asked for
     * @since 0.9.31
     */
    public void gotCommentReq(Peer peer, int num);

    /**
     * <p>Called when comments are received via ut_comment.
     *
     * @param peer the Peer that got the message.
     * @param comments the comments carried by the message
     * @since 0.9.31
     */
    public void gotComments(Peer peer, List<Comment> comments);

    /**
     * <p>Is the given hash banned?
     *
     * @param h the torrent's info hash, checked against the ban list
     * @return true if banned
     * @since 0.9.71
     */
    public boolean isBanned(Hash h);

    /**
     * <p>Ban the given hash.
     *
     * @param h the torrent's info hash to add to the ban list
     * @since 0.9.71
     */
    public void ban(Hash h);
}
