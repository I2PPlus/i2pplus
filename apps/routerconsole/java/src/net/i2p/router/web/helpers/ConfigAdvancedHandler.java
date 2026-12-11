package net.i2p.router.web.helpers;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import net.i2p.data.DataHelper;
import net.i2p.router.networkdb.kademlia.FloodfillNetworkDatabaseFacade;
import net.i2p.router.web.FormHandler;

/**
 * <p>Handles form submissions from the advanced configuration page.
 * Processes and saves changes to router configuration including floodfill settings
 * and advanced router properties. Validates permissions and applies configuration changes.
 */
public class ConfigAdvancedHandler extends FormHandler {
    /** <p>Creates a handler; the container calls it with no arguments before each submission. */
    public ConfigAdvancedHandler() {}
    /** <p>True when the form asks for the settings to be written. */
    private boolean _shouldSave;
    /** <p>Settings as they were before the form. */
    private String _oldConfig;
    /** <p>Settings as the form submitted them. */
    private String _config;
    /** <p>Property filter the page is showing. */
    private String _ff;

    @Override
    protected void processForm() {
        if (_shouldSave) {
            if ("ff".equals(_action) && _ff != null) {saveFF();}
            else if (isAdvanced()) {saveChanges();}
            else {addFormError(_t("Save disabled, edit the router.config file to make changes"), true);}
        }
    }

    /**
     * <p>Set whether to save configuration.
     * @param moo ignored; the value only marks saving as enabled
     */
    public void setShouldsave(String moo) { _shouldSave = true; }

    /**
     * <p>Set the floodfill status from form submission.
     *
     * @param ff the floodfill status
     * @since 0.9.20
     */
    public void setFf(String ff) {_ff = ff;}

    /**
     * <p>Set the config text.
     * @param val the config text
     */
    public void setNofilter_config(String val) {_config = val;}

    /**
     * <p>Set the previous config text for diff comparison.
     *
     * @param val the previous config text
     * @since 0.9.33
     */
    public void setNofilter_oldConfig(String val) {_oldConfig = val;}

    /**
     * <p>The user made changes to the config and wants to save them, so
     * lets go ahead and do so.
     * <p>
     * We saved the previous config in the form, so we do a diff between the two.
     * This will reduce the chance of undoing some change that happened in-between.
     */
    private void saveChanges() {
        if (_oldConfig != null && _config != null) {
            Properties oldProps = new Properties();
            Properties props = new Properties();

            try {
                DataHelper.loadProps(oldProps, new ByteArrayInputStream(DataHelper.getUTF8(_oldConfig)));
                DataHelper.loadProps(props, new ByteArrayInputStream(DataHelper.getUTF8(_config)));
            } catch (IOException ioe) {
                _log.error("Config error", ioe);
                addFormError(ioe.toString());
                addFormError(_t("Error updating the configuration - please see the error logs"), true);
                return;
            }

            // Create a set of keys from oldProps to track which keys are to be removed
            Set<String> keysToRemove = new HashSet<>(oldProps.stringPropertyNames());

            // Iterate through the entries in props
            for (Iterator<Map.Entry<Object, Object>> iter = props.entrySet().iterator(); iter.hasNext(); ) {
                Map.Entry<Object, Object> e = iter.next();
                String key = (String) e.getKey();
                String newValue = (String) e.getValue();
                String oldValue = oldProps.getProperty(key);

                // Remove the key from keysToRemove if it exists in props
                keysToRemove.remove(key);

                // If the value has not changed, remove the entry from props
                if (newValue.equals(oldValue)) {iter.remove();}
            }

            // Check if there are any changes left
            boolean noChange = props.isEmpty() && keysToRemove.isEmpty();

            // Save the changes to the configuration
            boolean saved = _context.router().saveConfig(props, keysToRemove);

            // Add appropriate form notices or errors based on the result
            if (noChange) {
                addFormNotice(_t("No changes made to the configuration"), true);
            } else if (saved) {
                addFormNoticeNoEscape(_t("Configuration saved successfully") + "<br>" +
                                      _t("Note") + ": " + _t("Some changes may require a restart to take effect."), true);
            } else {
                addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);
            }
        }
    }

    /**
     * <p>Save floodfill settings.
     *
     * @since 0.9.20
     */
    private void saveFF() {
        boolean saved = _context.router().saveConfig(ConfigAdvancedHelper.PROP_FLOODFILL_PARTICIPANT, _ff);
        if (_ff.equals("false") || _ff.equals("true")) {
            FloodfillNetworkDatabaseFacade fndf = (FloodfillNetworkDatabaseFacade) _context.netDb();
            boolean isFF = _ff.equals("true");
            // this will rebuild the RI, log in the event log, etc.
            fndf.setFloodfillEnabled(isFF);
        }
        if (saved) {addFormNotice(_t("Configuration saved successfully"), true);}
        else {addFormError(_t("Error saving the configuration (applied but not saved) - please see the error logs"), true);}
    }

}
