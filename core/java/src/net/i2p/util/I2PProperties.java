package net.i2p.util;

import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * <p>This class contains a number of properties ((key,value)-pairs).
 * Additionally, it adds the possibility for callbacks,
 * to allow immediate response to changing properties.
 */
public class I2PProperties extends Properties {

    /**
     * <p>Keep a list of callbacks to contact the interested parties
     * that want to know about property changes.
     */
    private final List<I2PPropertyCallback> _callbacks = new CopyOnWriteArrayList<>();

    /**
     * <p>Returns a shallow copy of this properties instance.
     */
    @Override
    public I2PProperties clone() {
        return (I2PProperties) super.clone();
    }

    /**
     * <p>Empty I2PProperties with no default values.
     */
    public I2PProperties() {
        super();
    }

    /**
     * <p>I2PProperties with the given default values.
     *
     * @param defaults the default property values
     */
    public I2PProperties(Properties defaults) {
        super(defaults);
    }

    /**
     * <p>Registers a callback for property change notifications.
     *
     * @param callback the callback to register
     */
    public void addCallBack(I2PPropertyCallback callback) {
        _callbacks.add(callback);
    }

    /**
     * <p>Unregisters a callback.
     *
     * @param callback the callback to remove
     */
    public void removeCallBack(I2PPropertyCallback callback) {
        _callbacks.remove(callback);
    }

    /**
     * <p>Store the property value and notify registered callbacks.
     *
     * @return the previous value, or null
     */
    @Override
    public Object setProperty(String key, String value) {
        Object returnValue = super.setProperty(key, value);
        for (I2PPropertyCallback callback : _callbacks) {
            callback.propertyChanged(key, value);
        }
        return returnValue;
    }

    /**
     * <p>Callback interface for property change notifications.
     *
     * @since 0.9.35
     */
    public interface I2PPropertyCallback {

        /**
         * <p>Notify that a property value changed.
         *
         * @param key the property name
         * @param value the new value
         */
        public void propertyChanged(String key, String value);
    }
}
