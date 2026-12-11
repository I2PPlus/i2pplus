package net.i2p.util;

/*
 * free (adj.): unencumbered; not under the control of others Written
 * by human in 2004 and released into the public domain with no
 * warranty of any kind, either expressed or implied.  It probably
 * won't make your computer catch on fire, or eat your children, but
 * it might.  Use at your own risk.
 *
 */

import java.util.Set;

/**
 * <p>Event dispatching interface.  It allows objects to receive and
 * notify data events (basically String-&gt;Object associations) and
 * create notification chains.  To ease the usage of this interface,
 * you could define an EventDispatcherImpl attribute called
 * <code>_event</code> (as suggested in EventDispatcherImpl documentation)
 * and cut'n'paste the following default implementation:
 * <p>
 * <code>
 * public EventDispatcher {@link #getEventDispatcher()} { return _event; }
 * public void attachEventDispatcher(IEventDispatcher e) { _event.attachEventDispatcher(e.getEventDispatcher()); }
 * public void detachEventDispatcher(IEventDispatcher e) { _event.detachEventDispatcher(e.getEventDispatcher()); }
 * public void notifyEvent(String e, Object a) { _event.notifyEvent(e,a); }
 * public Object getEventValue(String n) { return _event.getEventValue(n); }
 * public Set {@link #getEvents()} { return _event.getEvents(); }
 * public void {@link #ignoreEvents()} { _event.ignoreEvents(); }
 * public void {@link #unIgnoreEvents()} { _event.unIgnoreEvents(); }
 * public Object waitEventValue(String n) { return _event.waitEventValue(n); }
 * </code>
 * <p>
 * Deprecated - Used only by I2PTunnel.
 *
 */
public interface EventDispatcher {

    /**
     * <p>Object to be used to deliver events (usually
     * <code>this</code>, but YMMV).
     *
     * @return the event dispatcher
     */
    public EventDispatcher getEventDispatcher();

    /**
     * <p>Attach an EventDispatcher object to the events dispatching chain.  Note
     * that notification is not bidirectional (i.e. events notified to
     * <code>ev</code> won't reach the object calling this method).
     * Good luck, and beware of notification loops! :-).
     *
     * @param iev Event object to be attached
     */
    public void attachEventDispatcher(EventDispatcher iev);

    /**
     * <p>Detach the specified EventDispatcher object from the events dispatching chain.
     *
     * @param iev Event object to be detached
     */
    public void detachEventDispatcher(EventDispatcher iev);

    /**
     * <p>Deliver an event.
     *
     * @param event name of the event
     * @param args data being stored for that event
     */
    public void notifyEvent(String event, Object args);

    /**
     * <p>Retrieve the value currently associated with the specified
     * event value.
     *
     * @param name name of the event to query for
     * @return the event value
     */
    public Object getEventValue(String name);

    /**
     * <p>Retrieve the names of all the events that have been received.
     *
     * @return A set of event names
     */
    public Set<String> getEvents();

    /**
     * <p>Ignore further event notifications.
     *
     */
    public void ignoreEvents();

    /**
     * <p>Almost like the method above :-).
     *
     */
    public void unIgnoreEvents();

    /**
     * <p>Wait until the given event has received a value.
     *
     * @param name name of the event to wait for
     * @return value specified for that event
     */
    public Object waitEventValue(String name);
}
