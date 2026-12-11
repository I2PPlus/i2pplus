package net.i2p.util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;

/**
 * <p>A queue of messages, where each has an ID number.
 * Provide the ID back to the clear call, so you don't
 * erase messages you haven't seen yet.
 * <p>
 * Thread-safe.
 *
 * @since 0.9.33 adapted from SnarkManager
 */
public class UIMessages {

    /** <p>Most messages kept before the oldest is dropped. */
    private final int _maxSize;
    /** <p>Id the next message will get. */
    private int _count;
    /** <p>The messages still being shown. */
    private final LinkedList<Message> _messages;
    /** <p>Rendered messages, rebuilt when they change. */
    private List<String> _cachedStrings;
    /** <p>Message count the cache was built at. */
    private int _cachedCount = -1;

    /**
     * <p>Message buffer with the given capacity.
     *
     * @param maxSize the maximum number of messages to keep
     */
    public UIMessages(int maxSize) {
        if (maxSize < 1) throw new IllegalArgumentException();
        _maxSize = maxSize;
        _messages = new LinkedList<>();
    }

    /**
     * <p>Will remove an old message if over the max size.
     * Use if it does not include a link.
     * Escapes '&lt;' and '&gt;' before queueing.
     *
     * @param message text to queue, HTML-escaped before storage
     * @return the message id
     */
    public int addMessage(String message) {
        return addMessageNoEscape(message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"));
    }

    /**
     * <p>Use if it includes a link.
     * Does not escape '&lt;' and '&gt;' before queueing.
     *
     * @param message text to queue verbatim, so it may carry markup such as a link
     * @return the message id
     */
    public synchronized int addMessageNoEscape(String message) {
        _messages.offer(new Message(_count++, message));
        while (_messages.size() > _maxSize) {
            _messages.poll();
        }
        _cachedStrings = null;
        _cachedCount = -1;
        return _count;
    }

    /**
     * <p>The ID of the last message added, or -1 if never.
     * @return the last message i d
     */
    public synchronized int getLastMessageID() {
        return _count - 1;
    }

    /**
     * <p>Newest last, or empty list.
     * Provide id of last one back to {@link #clearThrough}.
     *
     * @return a new list of the retained messages, newest last; empty if none
     */
    public synchronized List<Message> getMessages() {
        if (_messages.peekLast() == null) return Collections.emptyList();
        return new ArrayList<>(_messages);
    }

    /**
     * <p>Newest last, or empty list.
     *
     * @return a copy (cached)
     * @since 0.9.46
     */
    public synchronized List<String> getMessageStrings() {
        if (_messages.peekLast() == null) return Collections.emptyList();
        // Return cached version if available and messages haven't changed
        if (_cachedStrings != null && _cachedCount == _count - 1) {
            return _cachedStrings;
        }
        // Build cache
        List<String> rv = new ArrayList<>(_messages.size());
        for (Message m : _messages) {
            rv.add(m.message);
        }
        _cachedStrings = rv;
        _cachedCount = _count - 1;
        return rv;
    }

    /**
     * <p>Remove all messages from the queue.
     */
    public synchronized void clear() {
        _messages.clear();
        _cachedStrings = null;
        _cachedCount = -1;
    }

    /**
     * <p>Remove all messages up to and including the given id.
     *
     * @param id message id to clear through
     */
    public synchronized void clearThrough(int id) {
        Message m = _messages.peekLast();
        if (m == null) {
            // nothing to do
        } else if (m.id <= id) {
            // easy way
            _messages.clear();
            _cachedStrings = null;
            _cachedCount = -1;
        } else {
            boolean modified = false;
            for (Iterator<Message> iter = _messages.iterator(); iter.hasNext(); ) {
                Message msg = iter.next();
                if (msg.id > id) break;
                iter.remove();
                modified = true;
            }
            if (modified) {
                _cachedStrings = null;
                _cachedCount = -1;
            }
        }
    }

    /**
     * <p>Check if there are any messages.
     *
     * @return true if no messages remain, false otherwise
     * @since 0.9.46
     */
    public synchronized boolean isEmpty() {
        return _messages.peekLast() == null;
    }

    /**
     * <p>Represents a single UI message with a unique identifier.
     * <p>Each message contains a sequential ID number and the message text.
     * The ID is used to track which messages have been viewed and to
     * selectively clear messages from the queue.</p>
     */
    public static class Message {
        /** <p>Sequential identifier. */
        public final int id;
        /** <p>The message text. */
        public final String message;

        /**
         * <p>Records one message with its id.
         *
         * @param i the message's id
         * @param msg the text to show
         */
        private Message(int i, String msg) {
            id = i;
            message = msg;
        }

        /**
         * <p>Message text.
         */
        @Override
        public String toString() {
            return message;
        }
    }
}
