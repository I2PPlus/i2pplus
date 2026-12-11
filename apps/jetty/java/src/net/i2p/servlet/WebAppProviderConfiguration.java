package net.i2p.servlet;

import net.i2p.I2PAppContext;
import org.apache.tomcat.SimpleInstanceManager;
import org.eclipse.jetty.deploy.providers.WebAppProvider;
import org.eclipse.jetty.webapp.Configuration;
import org.eclipse.jetty.webapp.WebAppContext;

/**
 * <p>Work around the
 * "No org.apache.tomcat.InstanceManager set in ServletContext" problem
 * for eepsites with webapps.
 *
 * See WebAppStarter and WebAppConfiguration for the console version.
 *
 * @since 0.9.41
 */
public class WebAppProviderConfiguration {

    /**
     * <p>{@link #configure} takes the provider it configures as an argument, so a bare instance is
     * how jetty.xml invokes it.
     */
    public WebAppProviderConfiguration() {}

    /**
     * <p>Modified from routerconsole WebAppStarter.
     * MUST be called from jetty.xml after the WebAppProvider is created.
     * @param wap the provider whose configuration class list is extended with WAPConfiguration and whose temp dir is redirected to the router's
     */
    public static void configure(WebAppProvider wap) {
        String[] classNames = WebAppContext.getDefaultConfigurationClasses();
        int sz = classNames.length;
        String[] newClassNames = new String[sz + 1];
        for (int j = 0; j < sz; j++) {newClassNames[j] = classNames[j];}
        newClassNames[sz] = WAPConfiguration.class.getName();
        wap.setConfigurationClasses(newClassNames);
        // set the temp dir while we're at it, so the extracted wars don't end up in /tmp
        wap.setTempDir(I2PAppContext.getGlobalContext().getTempDir());
    }

    /**
     * <p>Configuration class for web app provider to set up Tomcat instance manager.
     * @since 0.9.41
     */
    public static class WAPConfiguration implements Configuration {

        /**
         * <p>A Jetty configuration class whose methods are all driven by the context Jetty
         * passes in, so a bare instance is how Jetty instantiates it.
         */
        public WAPConfiguration() {}

        public void deconfigure(WebAppContext context) {
            // no-op
        }

        public void configure(WebAppContext context) throws Exception {
            // http://stackoverflow.com/questions/17529936/issues-while-using-jetty-embedded-to-handle-jsp-jasperexception-unable-to-com
            // https://github.com/jetty-project/embedded-jetty-jsp/blob/master/src/main/java/org/eclipse/jetty/demo/Main.java
            context.getServletContext().setAttribute("org.apache.tomcat.InstanceManager", new SimpleInstanceManager());
        }

        public void cloneConfigure(WebAppContext template, WebAppContext context) {
            // no-op
        }

        public void destroy(WebAppContext context) {
            // no-op
        }

        public void preConfigure(WebAppContext context) {
            // no-op
        }

        public void postConfigure(WebAppContext context) {
            // no-op
        }
    }
}
