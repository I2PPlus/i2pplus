<%@page contentType="text/html" pageEncoding="UTF-8" trimDirectiveWhitespaces="true" buffer="64kb"%>
<!DOCTYPE HTML>
<%@include file="../head.jsi"%>
<%  String pageTitlePrefix = ctx.getProperty("routerconsole.pageTitlePrefix");
    pageTitlePrefix = (pageTitlePrefix != null) ? pageTitlePrefix + ' ' : "";
%>
<title><%=pageTitlePrefix%> <%=intl._t("Advanced Configuration Help - I2P+")%></title>
</head>
<body>
<%@include file="../sidebar.jsi"%><h1 class=hlp><%=intl._t("Advanced Configuration Help")%></h1>
<div class=main id=help>
<div class=confignav>
<span class=tab><a href="/help/configuration" title="<%=intl._t("Configuration")%>"><%=intl._t("Configuration")%></a></span>
<span class=tab2 id=adv><span><%=intl._t("Advanced Settings")%></span></span>
<span class=tab><a href="/help/ui" title="<%=intl._t("User Interface")%>"><%=intl._t("User Interface")%></a></span>
<span class=tab><a href="/help/reseed" title="<%=intl._t("Reseeding")%>"><%=intl._t("Reseeding")%></a></span>
<span class=tab><a href="/help/tunnelfilter" title="<%=intl._t("Tunnel Filtering")%>"><%=intl._t("Tunnel Filtering")%></a></span>
<span class=tab><a href="/help/jsonrpc" title="<%=intl._t("Console API")%>"><%=intl._t("JSONRPC")%></a></span>
<span class=tab><a href="/help/faq" title="<%=intl._t("Frequently Asked Questions")%>"><%=intl._t("FAQ")%></a></span>
<span class=tab><a href="/help/newusers" title="<%=intl._t("New User Guide")%>"><%=intl._t("New User Guide")%></a></span>
<span class=tab><a href="/help/webhosting" title="<%=intl._t("Web Hosting")%>"><%=intl._t("Web Hosting")%></a></span>
<span class=tab><a href="/help/hostnameregistration" title="<%=intl._t("Hostname Registration")%>"><%=intl._t("Hostname Registration")%></a></span>
<span class=tab><a href="/help/troubleshoot" title="<%=intl._t("Troubleshoot")%>"><%=intl._t("Troubleshoot")%></a></span>
<span class=tab><a href="/help/glossary" title="<%=intl._t("Glossary")%>"><%=intl._t("Glossary")%></a></span>
<span class=tab><a href="/help/legal" title="<%=intl._t("Legal")%>"><%=intl._t("Legal")%></a></span>
<span class=tab><a href="/help/changelog" title="<%=intl._t("Change Log")%>"><%=intl._t("Change Log")%></a></span>
</div>

<div id=advancedsettings>
<h2><%=intl._t("Advanced Router Configuration")%></h2>

<p class=infohelp><%=intl._t("The router configuration options listed below are not available in the user interface, usually because they are rarely used or provide access to advanced settings that most users will not need. This is not a comprehensive list. Some settings will require a restart of the router to take effect. Note that all settings are case sensitive. You will need to edit your <code>router.config</code> file to add options, or, once you have added <code>routerconsole.advanced=true</code> to the router.config file, you may edit settings within the console on the <a href=/configadvanced>Advanced Configuration page</a>.")%></p>

<table id=configinfo>

<tr class=section><th>RouterConsole</th></tr>

<tr class=config><th id=advancedconsole>routerconsole.advanced={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, additional functionality will be enabled in the console and the user will be able to edit settings directly on the <a href=/configadvanced>Advanced Configuration page</a>. Extra display options are provided in the <a href=/netdb>Network Database section</a>, including the <a href='/netdb?show=sybils'>Sybil Analysis tool</a>, and there are additional configuration options on the <a href=/configclients>Clients Configuration page</a>. This will also enable the installation of unsigned updates, manual configuration of the news URL, and additional sections on the sidebar.")%></td></tr>

<tr class=config><th>routerconsole.allowedHosts={hostname,hostname2}</th></tr>
<tr><td><%=intl._t("Additional host names the console answers to, beside the address it is bound to and the localhost names, which are always accepted. Separate several with spaces or commas. This matters when the console is bound to a wildcard address such as <code>0.0.0.0</code> to reach it from the local network: browsing by a host name then requires naming that host name here, or every page is refused with a 403, while reaching it by numeric address always works. A name written with a port is matched on its name alone. A restart is required. [Default is none]")%></td></tr>

<tr class=config><th>routerconsole.allowUntrustedPlugins={true|false}</th></tr>
<tr><td><%=intl._t("Plugins signed with the cryptographic key of the developer are the recommended format, but if you wish to install unsigned plugins (.zip) you can set this to true. Note that you may still encounter issues attempting to install an unsigned plugin if the developer has included additional checks in the plugin build process.")%></td></tr>

<tr class=config><th>routerconsole.auth.webapps={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, the console login also guards the other webapps served on the console port: I2PSnark, the addressbook, webmail and the graph images. Those webapps already share the console session cookie, so one login covers them. A router with no console password is unaffected until a password is set or <code>routerconsole.enforceLogin</code> is enabled. [Disabled by default]")%></td></tr>

<tr class=config><th>routerconsole.browser={/path/to/browser}</th></tr>
<tr><td><%=intl._t("This setting allows the manual selection of the browser which I2P will launch on startup (if the console is <a href=/configservice#browseronstart>configured</a> to launch a browser on startup), overriding the OS default browser. For more information, see the <a href=#alternative_browser>FAQ entry</a> above.")%></td></tr>

<tr class=config><th>routerconsole.enableCompression={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, this enables gzip compression for the router console and default web applications. [Enabled by default]")%></td></tr>

<tr class=config><th>routerconsole.enablePluginInstall={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, this enables plugin installation on the <a href=/configplugins>Plugin Configuration page</a>. [Enabled by default]")%></td></tr>

<tr class=config><th>routerconsole.enableReverseLookups={true|false}  <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, this setting enables reverse DNS lookups for peers, triggered when displaying the country flag of a peer or when the hostname or domain is explicitly displayed in the console, or when the peer's RouterInfo is written to disk. In order to avoid repeat lookups, it's recommended to configure a generous caching policy for DNS lookups of 10 minutes or more, and to configure a privacy respecting DNS server in your operating system. [Disabled by default, restart required]")%></td></tr>

<tr class=config><th>routerconsole.enforceLogin={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, the router console will require login authentication. If no password is set, you will be required to set one on the login page. When set to false, the console is accessible without login if no passwords are configured. [Default is false, will be enabled by default in a future release for CSRF defense]")%></td></tr>

<tr class=config><th>routerconsole.pageTitlePrefix={string} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting permits a custom text prefix to be set for the page title on router console pages, potentially useful when you have multiple consoles open on browser tabs and want an easy method to differentiate between them.")%></td></tr>

<tr class=config><th>routerconsole.redirectToHTTPS={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, accessing the router console via http:// when https:// is enabled will automatically redirect to https. To configure router console access, edit the settings in your <code>clients.config</code> file in your profile directory (<i>not</i> the application installation directory). [Enabled by default]")%></td></tr>

<tr class=config><th>routerconsole.showPeerTestAvg={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will display a Peer Test Average readout in the Congestion section of the sidebar, calculated by adding the successful peer test average and the average excess time taken by failed tests. The average value may be used as a guide to determine the optimal <code>router.peerTestTimeout</code> value. [Default is false]")%></td></tr>

<tr class=config><th>routerconsole.sidebarGraphDirection={ltr|rtl} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Sets the render direction for the sidebar bandwidth graph. When set to rtl (the default), the graph renders right-to-left with newest data on the right. When set to ltr, the graph renders left-to-right with newest data on the left. [Default is rtl]")%></td></tr>

<tr class=config><th>routerconsole.sidebarGraphLegacy={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, the sidebar bandwidth graph uses the legacy RRD4J SVG renderer. When set to false, the new dual-baseline canvas renderer is used, with gradient fills, glow effects, and a split inbound/outbound display. [Default is false]")%></td></tr>

<tr class=config><th>routerconsole.sidebarGraphMinutes={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The time period, in minutes, displayed in the sidebar bandwidth graph. Values outside the valid range (2–30) are clamped. [Default is 20]")%></td></tr>

<tr class=config><th>routerconsole.sidebarGraphSplit={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true (the default), inbound and outbound traffic are displayed in a split view with a center baseline, with outbound spikes upward and inbound spikes downward. When set to false, both lines are displayed in overlay mode from the top of the graph with a configurable composite blend. [Default is true]")%></td></tr>

<tr class=config><th>routerconsole.sitemapSites={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will display the <i>Sites of Interest</i> links on <a href=/sitemap>the sitemap</a>. [Default is false]")%></td></tr>

<tr class=config><th>routerconsole.unifiedSidebar={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will present the standard sidebar on the homepage, enabling configuration via <a href=/configsidebar>the sidebar configuration page</a>. [Default is false]")%></td></tr>

<tr class=section><th>Directories</th></tr>

<tr class=config><th id=dirlog>i2p.dir.log={/path}</th></tr>
<tr><td><%=intl._t("Directory for the log files: the router's rotating logs, the event log shown on the <a href=/events>Event Log page</a>, the ban log, the addressbook log and the <code>wrapper.log</code> written by the service wrapper. Defaults to a <code>logs</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=dirkeys>i2p.dir.keys={/path}</th></tr>
<tr><td><%=intl._t("Directory for the private key files: a <code>destinations</code> subdirectory with one <code>.dat</code> file per tunnel destination, a <code>destinations-backup</code> subdirectory with the key file of every destination deleted in the tunnel manager, and a <code>keystore</code> subdirectory with the console's HTTPS certificate and the other keystores. The router's own identity is not here - see <code>i2p.dir.identity</code>. Defaults to a <code>PrivateKeys</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=diridentity>i2p.dir.identity={/path}</th></tr>
<tr><td><%=intl._t("Directory for the router's own identity: <code>router.keys.dat</code>, the key file holding its private keys, and <code>router.info</code>, the router info it publishes, built and signed from that key file. Copying the directory to another installation moves the router's identity there, and removing it gives this router a new identity and address on the next start. A <code>readme.txt</code> in the directory explains it. Defaults to a <code>routerId</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr><td class=infohelp><%=intl._t("Every one of these directories is named by the setting above, so a value in a configuration file - <code>privKeyFile=</code> for a tunnel, <code>loggerFilenameOverride=</code> for the router log, a filter definition's <code>record</code> line - is normally just a file name in that directory, and an absolute path is still used as given. On the first start after an upgrade, the files that were loose in the data directory are moved into these directories once, the paths that named them are rewritten, and the new locations are reported in the router logs and on the <a href=/i2ptunnel>client tunnels page</a>. Set the properties before that start to choose other locations. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=diraddressbook>i2p.dir.addressbook={/path}</th></tr>
<tr><td><%=intl._t("Directory for the address books the <a href=/addressbook>addressbook page</a> edits - <code>hosts.txt</code>, <code>userhosts.txt</code> and <code>privatehosts.txt</code> - and for the naming-service database <code>hostsdb.blockfile</code>. Defaults to an <code>addressbook</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=dircache>i2p.dir.cache={/path}</th></tr>
<tr><td><%=intl._t("Directory for the regenerable caches: the reverse DNS cache, the blinded build cache, the round-robin database the graphs are drawn from, and the archive of news entries the console has fetched. None of it is configuration and none of it is worth backing up. Defaults to a <code>cache</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=dirfeed>i2p.dir.feed={/path}</th></tr>
<tr><td><%=intl._t("Directory for what the console's news fetcher leaves behind: the news feed the front page renders, and the blocklist the same signed feed carries, which the router enforces. Defaults to a <code>feed</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=dirhttpblock>i2p.dir.httpblock={/path}</th></tr>
<tr><td><%=intl._t("Directory for the HTTP server tunnels' blocklists: <code>httpblocklist.txt</code>, the text to refuse in a request, one entry per line, and <code>blockedclients.txt</code>, the destinations that were refused. A <code>readme.txt</code> in the directory explains the format. Defaults to an <code>httpblock</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=config><th id=dirpid>i2p.dir.pid={/path}</th></tr>
<tr><td><%=intl._t("Directory for the process files: the <code>i2p.pid</code>, <code>i2p.status</code> and <code>i2p.java.status</code> files written by the service wrapper, and the <code>router.ping</code> file the router writes to show it is alive. The <code>i2prouter</code> script names the same directory, and the router points an older copy of that script at it, changing only the lines the shipped script writes. Defaults to a <code>run</code> directory under the router data directory. Requires a restart. [I2P+ 0.9.72]")%></td></tr>

<tr class=section><th>Router</th></tr>

<tr class=config><th>router.banlistIntroducers={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will ban routers that advertise more than the five introducers the SSU2 specification allows on a single transport address, adding them to the session banlist. The check runs as a RouterInfo is stored or looked up, and during the SSU2 handshake. [Default is true]")%></td></tr>

<tr class=config><th>router.banlistInvalidVersion={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will ban routers that publish a router version above every version that has been released. No released version reaches that ceiling, so the RouterInfo was built by hand, usually by a scanner probing for netdb storage. The ban lasts 24 hours. [Default is true]")%></td></tr>

<tr class=config><th>router.banlistLU={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, bans for one hour, and disconnects from, every router that publishes a bandwidth tier of 12 or 32 KBps together with the unreachable flag, or with no reachability flag at all, adding them to the session banlist. It does not change which RouterInfos are kept on disk - unreachable and low bandwidth peers are not persisted either way. [Default is false]")%></td></tr>

<tr class=config><th>router.banlistPubDate={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will ban routers whose RouterInfo carries an impossible publication date, for 24 hours. The RouterInfo is rejected either way; this controls only whether the identity is also banlisted. [Default is true]")%></td></tr>

<tr class=config><th>router.banlistRUCaps={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will ban routers that publish both the reachable and the unreachable capability flag at once. The two flags are mutually exclusive, so a router publishing both has assembled its own RouterInfo rather than measured its reachability. The ban lasts 24 hours. [Default is true]")%></td></tr>

<tr class=config><th>router.banlistXG={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when set to true, will block direct communication from all X tier routers that publish a G congestion cap and are neither reachable or unreachable, adding them to the session banlist. [Default is false]")%></td></tr>

<tr class=config><th>router.banlogger.maxArchives={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The maximum number of session banlog archive files to keep. When exceeded, older archives are deleted. [Default is 5]")%></td></tr>

<tr class=config><th>router.blockCountries={countrycode,countrycode2} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting enables requests from routers in the specified countries to be blocked and banned as soon as a direct tunnel request is made. Countries must be specified as two letter country codes, separated with commas. e.g. router.blockCountries=cn,ru")%></td></tr>

<tr class=config><th>router.blocklist.enable={true|false}</th></tr>
<tr><td><%=intl._t("This setting determines whether or not the router should use the provided <i>blocklist.txt</i> file and any user configured blocklists to enable banning of routers by hash or ip address. Ranges and net masks are supported for IPv4 but not IPv6. See the <i>blocklist.txt</i> in your I2P+ application directory for more info. [Enabled by default, restart required]")%></td></tr>

<tr class=config><th>router.blocklist.expireInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting permits an expiry time to be configured (in seconds) for bans enforced via blocklists. By default bans persist for the duration of the router session. [Restart required]")%></td></tr>

<tr class=config><th>router.blocklist.file={/path/to/additional_blocklist.txt}</th></tr>
<tr><td><%=intl._t("This setting, when configured with a path pointing at a valid blocklist file, enables an additional, user-configured blocklist to be loaded at router startup. [Disabled by default, restart required]")%></td></tr>

<tr class=config><th>router.blocklistTor.enable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines whether or not the router should use the provided <i>blocklist_tor.txt</i> file in your I2P+ application directory to enable banning of routers operating from Tor exit node ip addresses. [Enabled by default, restart required]")%></td></tr>

<tr class=config><th>router.blockOldRouters={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, the router will not block tunnel build requests from slower or unreachable routers running older versions. [Default is true, restart required]")%></td></tr>

<tr class=config><th>router.buildConcurrencyMultiplier={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Multiplier applied to the base tunnel build concurrency. The effective concurrency is baseBuildRate * multiplier, clamped by maxConcurrentBuilds. Higher values accelerate pool recovery but increase network load. [Default is 1.0]")%></td></tr>

<tr class=config><th>router.buildHandlerMaxQueue={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of pending tunnel build jobs in the BuildHandler queue. When the queue exceeds this limit, new build requests are rejected to prevent job queue overload. [Default is 256]")%></td></tr>

<tr class=config><th>router.buildHandlerThreads={n}</th></tr>
<tr><td><%=intl._t("Allocate number of processor threads for building tunnels. If your processor supports hyperthreading or simultaneous multithreading, you may multiply the number of processor cores by 2 to get the maximum number of threads to allocate, otherwise number of processor cores = maximum number of threads available. Note that you may wish to allocate less than the theoretical maximum to ensure you have headroom for other tasks.")%></td></tr>

<tr class=config><th>router.codelBacklog={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the maximum number of messages above the maximum queue value before further messages are dropped. [Default is 384, or 256 on slow systems]")%></td></tr>

<tr class=config><th>router.codelInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in milliseconds) determines how long a packet may stay in the CoDel queue before it is dropped. Default is 50ms. [Restart required]")%></td></tr>

<tr class=config><th>router.codelMaxQueue={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the maximum number of messages in the outbound queue before it is marked as full. [Default is 1024, or 512 on slow systems]")%></td></tr>

<tr class=config><th>router.codelTarget={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in milliseconds) allows you to manually configure the queue delay target value for the CoDel queue management system. Default is 5ms. [Restart required]")%></td></tr>

<tr class=config><th>router.defaultProcessingTimeThrottle={n}</th></tr>
<tr><td><%=intl._t("This setting, in milliseconds, overrides the default message processing time limit (indicated as <i>Message Delay</i> in the Congestion sidebar section) before the router is determined to be congested and transit tunnel requests are rejected. [Default is 2000ms, or 3000ms if the router is flagged as slow]")%></td></tr>

<tr class=config><th>router.disableTunnelTesting={true|false}</th></tr>
<tr><td><%=intl._t("Periodically test tunnels to determine the average lag, and display the results in the Congestion sidepanel section. To enable, set this value to false. [Default is false]")%></td></tr>

<tr class=config><th>router.dynamicJobScaling={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Enable dynamic scaling of job runners based on queue load. When enabled, the router automatically scales the number of job runner threads up or down based on ready job count and lag. [Default is true]")%></td></tr>

<tr class=config><th>router.dynamicKeys={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, the router will change its identity and UDP port every time the router restarts. [Default is false]")%></td></tr>

<tr class=config><th>router.enableTransitThrottle={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, the router will not throttle tunnel build requests from other routers, and should be used with caution. [Default is true, restart required]")%></td></tr>

<tr class=config><th>router.excludePeerCaps={netDBcaps}</th></tr>
<tr><td><%=intl._t("This setting determines which <a href=/profiles#profile_defs>peer capabilities</a> will not be used to build your router's tunnels. e.g. <code>router.excludePeerCaps=LMN</code>")%></td></tr>

<tr class=config><th>router.expireRouterInfo={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in hours) determines how old a RouterInfo in the NetDb is (its last known publication date) before it's classified as stale and deleted. [Default is 28 hours unless the router is a Floodfill, in which case the default is 8 hours]")%></td></tr>

<tr class=config><th>router.exploreBredth={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the number of peers to explore in parallel when the Peer Exploration Job runs [default is 1 peer at a time when more than 3000 peers are known]. Note that increasing this value will increase the bandwidth requirements for the exploration, and setting this value too high may cause excessive message delay and interfere with other services, so use with caution!")%></td></tr>

<tr class=config><th>router.exploreBuckets={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the number of NetDb DHT buckets the Peer Exploration Job will reference when run. By default, the number of buckets to explore will vary depending on whether the router has been running for over an hour, if the router is hidden or in the 'K' bandwidth tier, and the number of known routers.")%></td></tr>

<tr class=config><th>router.explorePeersDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in seconds) allows you to override the delay between runs of the Peer Exploration Job which attempts to locate new peers to add to the NetDb. The job will run every 80 seconds by default, or if the router is experiencing job or message lag, every 3 minutes. If the size of the NetDb reaches 4000 peers, the pause will increase to 15 minutes. You may wish to increase the delay if your NetDb is well-populated (over 2000 peers), or if you wish to reduce overall bandwidth usage. Note: For Floodfill routers, this job does not run.")%></td></tr>

<tr class=config><th>router.exploreQueue={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the maximum number of peer hashes to queue for exploration. In I2P the maximum is 128, and in I2P+ the default value is 512.")%></td></tr>

<tr class=config><th>router.exploreWhenFloodfill={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines whether a router acting as a floodfill will explore the NetDb to learn about new peers. [Default is false, restart required]")%></td></tr>

<tr class=config><th>router.forceUnreachable={true|false}</th></tr>
<tr><td><%=intl._t("This setting, when set to true, prevents a router from directly communicating with other routers, forcing the use of introducers. [Default is false unlesss router is in hidden mode]")%></td></tr>

<tr class=config><th>router.hideFloodfillParticipant={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, if your router is serving as a floodfill for the network, your <a href=/configadvanced#ffconf>floodfill participation</a> will be hidden from other routers.")%></td></tr>

<tr class=config><th>router.idleTunnelDetectionPeriod={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The period in milliseconds to check for idle tunnels. Tunnels with no traffic for this period may be dropped. [Default is 300000 (5 min)]")%></td></tr>

<tr class=config><th>router.idleTunnelMinMessages={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The minimum number of messages a tunnel must have processed in the detection period to be considered active. Tunnels below this threshold are candidates for removal. [Default is 1]")%></td></tr>

<tr class=config><th>router.idleTunnelScanInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The interval in milliseconds between scans for idle transit tunnels. [Default is 60000 (1 min)]")%></td></tr>

<tr class=config><th>router.inboundClientExcludeSlow={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, slow peers may be selected as hops for inbound client tunnels. [Default is true]")%></td></tr>

<tr class=config><th>router.inboundClientExcludeUnreachable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, unreachable peers may be selected as hops for inbound client tunnels. [Default is false]")%></td></tr>

<tr class=config><th>router.inboundExploratoryExcludeSlow={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, slow peers (high tunnel test times) may be selected as hops for inbound exploratory tunnels. [Default is true]")%></td></tr>

<tr class=config><th>router.inboundExploratoryExcludeUnreachable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, unreachable peers may be selected as hops for inbound exploratory tunnels. [Default is false]")%></td></tr>

<tr class=config><th>router.maxJobRunners={n}</th></tr>
<tr><td><%=intl._t("Defines the maximum number of parallel <a href=/jobs>jobs</a> that can be run. The default value is determined by the amount of memory allocated to the JVM via <code>wrapper.config</code>, and is set at 3 for less than 64MB, 4 for less than 256M, or 5 for more than 256MB. Note: A change to this setting requires a restart of the router.")%></td></tr>

<tr class=config><th>router.maxParticipatingTunnels={n}</th></tr>
<tr><td><%=intl._t("Determines the maximum number of participating tunnels the router can build. To disable participation completely, set to 0. [Default is 8000, or 2000 if running on Arm or Android]")%></td></tr>

<tr class=config><th>router.maxTunnelPercentage={n}</th></tr>
<tr><td><%=intl._t("Defines the maximum percentage of active local tunnels (client and exploratory) that a peer will be used for. [Default is 10% in I2P+, 33% in I2P]")%></td></tr>

<tr class=config><th>router.maxWaitingJobs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The maximum number of waiting jobs in the queue before aggressive job dropping is triggered. When exceeded, non-critical jobs are dropped to reduce queue pressure. [Default is 48, or 24 on slow systems]")%></td></tr>

<tr class=config><th>router.minJobRunners={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Defines the minimum number of parallel <a href=/jobs>job runners</a>. The router will not scale down below this number. Default is 4, minimum is 1. This setting is dynamic and takes effect without restart.")%></td></tr>

<tr class=config><th>router.minThrottleTunnels={n}</th></tr>
<tr><td><%=intl._t("This setting allows you to configure the minimum number of hosted participating tunnels before the router starts to reject tunnel requests based on anticipated bandwidth requirements. [Default is 100 if system is running Android, 800 if system is running on ARM and less than 4 cores available, 1200 if system is running on ARM and 4 or more cores available, otherwise 2500]")%></td></tr>

<tr class=config><th>router.minVersionAllowed={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting allows you to exclude older routers from your NetDb. Routers older than the default or the value you set will be deleted from the NetDb and banned for the duration of the router session. By default, routers older than 0.9.20 are excluded. Note: starting with I2P+ version 0.9.46+, only routers running very recent versions are used for building local tunnels. [Restart required]")%></td></tr>

<tr class=config><th>router.networkDatabase.flat={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, the router info files stored in your profile's netDB directory will not be split into 64 sub-directories. [Default is false]")%></td></tr>

<tr class=config><th>router.outboundClientExcludeSlow={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, slow peers may be selected as hops for outbound client tunnels. [Default is true]")%></td></tr>

<tr class=config><th>router.outboundClientExcludeUnreachable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, unreachable peers may be selected as hops for outbound client tunnels. [Default is false]")%></td></tr>

<tr class=config><th>router.outboundExploratoryExcludeSlow={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, slow peers may be selected as hops for outbound exploratory tunnels. [Default is true]")%></td></tr>

<tr class=config><th>router.outboundExploratoryExcludeUnreachable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to false, unreachable peers may be selected as hops for outbound exploratory tunnels. [Default is false]")%></td></tr>

<tr class=config><th>router.overrideIsSlow={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, your router will not be classified as slow, regardless of the specifications of your host system. Ordinarily, routers running on hosts with the following characteristics will be classified as slow, and various performance-related router options will be modified accordingly:")%>
<ul>
<li><%=intl._t("Host OS running Android")%></li>
<li><%=intl._t("Host OS running on ARM (MacOS excepted)")%></li>
<li><%=intl._t("32bit host OS running with less than 4 detected cores")%></li>
<li><%=intl._t("64bit host OS running with 1 detected core and less than 384MB allocated to the JVM")%></li>
<li><%=intl._t("Less than 256MB allocated to the JVM")%></li>
<li><%=intl._t("Router running a non-native, software emulated version of the Java BigInteger library")%></li>
</ul></td></tr>

<tr class=config><th>router.peerTestConcurrency={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the number of peer tests to run concurrently, used to determine peer latency. When tunnel build success drops below 50%, concurrency is halved to avoid adding load during a failure cascade. [Default varies: 1 on slow systems, 2 on single/dual-core, 4 otherwise]")%></td></tr>

<tr class=config><th>router.peerTestDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines the delay between peer test jobs, configured in milliseconds. [Default is 300000 (5 min)]")%></td></tr>

<tr class=config><th>router.peerTestTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("To determine peer latency, this setting allocates the maximum time a peer test should take before being considered a failure, configured in milliseconds. In the event that the timeout is configured lower than the average successful test, the average successful test value will be used. [Default is 10000 (10s)]")%></td></tr>

<tr class=config><th>router.penaltyCapD={n}</th></tr>
<tr><td><%=intl._t("Penalty multiplier applied to a peer's capacity value when the peer publishes a 'D' congestion cap (moderate congestion). Higher values reduce the peer's effective capacity more aggressively. [Default is 2.5]")%></td></tr>

<tr class=config><th>router.penaltyCapE={n}</th></tr>
<tr><td><%=intl._t("Penalty multiplier applied to a peer's capacity value when the peer publishes an 'E' congestion cap (severe congestion). [Default is 4.75]")%></td></tr>

<tr class=config><th>router.pruneEarlyExpiryDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Time in milliseconds before expiration when pruned tunnels are marked for early expiry, giving replacement tunnels time to build. Higher values allow more overlap between old and new tunnels. [Default is 120000 (2 minutes)]")%></td></tr>

<tr class=config><th>router.publishPeerRankings={true|false}</th></tr>
<tr><td><%=intl._t("This setting determines whether stats about our router are sporadically published to the NetDb. [Default is false]")%></td></tr>

<tr class=config><th>router.pumpInitialOutboundQueue={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting configures the initial size of the outbound message queue. [Default is 64]")%></td></tr>

<tr class=config><th>router.pumpMaxInboundMsgs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting configures the maximum number of inbound messages queued per cycle (pump). [Default is 24]")%></td></tr>

<tr class=config><th>router.pumpMaxInboundQueue={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting configures the maximum size of the inbound message queue. [Default is 1024]")%></td></tr>

<tr class=config><th>router.pumpMaxOutboundMsgs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting configures the maximum number of outbound messages queued per cycle (pump). [Default is 64]")%></td></tr>

<tr class=config><th>router.rebuildKeys={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, the router will change its identity and UDP port when the router restarts and then delete the key from router.config to prevent further changes. [Default is false]")%></td></tr>

<tr class=config><th>router.refreshRouterDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in milliseconds) allows you to manually configure the delay between router refresh updates run by the Refresh Routers Job. By default the pause between refreshes is determined by the size of the NetDb, and introduces some randomness in the timing to mitigate traffic analysis. For values lower than 2000 milliseconds, increasing the value of <code>router.refreshTimeout</code> is recommended. Note that setting this value below 2000 milliseconds will increase your network traffic and may introduce job lag, and is not recommended for sustained use.")%></td></tr>

<tr class=config><th>router.refreshSkipIfYounger={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in hours) allows you to manually configure how old a RouterInfo is in order for it to be checked by the Refresh Routers Job. By default, the age of a RouterInfo before a refresh is intitiated scales according to the size of the NetDb, increasing as the NetDb grows in size. A value of 0 will force the Router Refresh Job to check every router in the NetDb, regardless of age.")%></td></tr>

<tr class=config><th>router.refreshTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in seconds) allows you to manually configure the amount of time to wait before an attempt to refresh a router is determined to have failed. [The default is 20 seconds]")%></td></tr>

<tr class=config><th>router.refreshUninteresting={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting determines whether routers classified as uninteresting (K or L tier, unreachable or older than 0.9.50) are checked during the refresh router process after 1 hour of uptime. [Default is false]")%></td></tr>

<tr class=config><th>router.relaxCongestionCaps={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, this setting will relax the conditions required for your router to publish congestion caps, specifically when it's determined that your bandwidth usage is high. Other conditions, such as high job lag or a router classified as slow, will still cause caps to be published. [Default is false]")%></td></tr>

<tr class=config><th>router.scaleCheckInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The interval in milliseconds between job runner scaling checks. [Default is 2000 (2s)]")%></td></tr>

<tr class=config><th>router.scaleCooldown={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The cooldown period in milliseconds between scale operations. [Default is 10000 (10s)]")%></td></tr>

<tr class=config><th>router.scaleDownLagThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The job queue lag threshold in milliseconds that allows scaling down job runners. When max lag stays below this value, excess runners are stopped. [Default is 5]")%></td></tr>

<tr class=config><th>router.scaleFeedbackEnabled={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Enable the feedback mechanism that automatically rolls back ineffective scale-up operations. If lag increases after adding runners, they will be removed. [Default is true]")%></td></tr>

<tr class=config><th>router.scaleUpJobsRatio={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The ratio of ready jobs to active runners that triggers scaling up. If readyJobs > activeRunners * ratio, additional runners are started. [Default is 1.2]")%></td></tr>

<tr class=config><th>router.scaleUpLagThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The job queue lag threshold in milliseconds that triggers scaling up job runners. When max lag exceeds this value, additional runners are started. [Default is 10]")%></td></tr>

<tr class=config><th>router.throttleRejectExponent={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Controls the steepness of the rejection probability curve when bandwidth usage approaches capacity. Lower values give a smoother transition (less aggressive rejection at moderate load). [Default is 10]")%></td></tr>

<tr class=config><th>router.tunnel.pruneEarlyExpiryDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The time in milliseconds before expiration to mark tunnels for early expiry when the Remove Slow Tunnels job prunes slow or excess tunnels. Higher values allow more time for new tunnels to build. [Default is 30000]")%></td></tr>

<tr class=config><th>router.tunnel.slowThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The latency threshold in milliseconds for removing slow tunnels from <a href=/tunnels>local tunnel pools</a>. Tunnels with latency above this threshold will be removed if the pool exceeds the minimum tunnel count. Set to 0 to use 1 second or the lowest recorded latency from all pools, whichever is higher. [Default is 0]")%></td></tr>

<tr class=config><th>router.tunnel.slowThresholdMin={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The minimum number of tunnels to keep in each pool when removing slow tunnels (minimum 2), overriding the configured tunnel quantity. Set to 0 to use the configured quantity per pool. [Default is 0]")%></td></tr>

<tr class=config><th>router.tunnel.slowTunnelInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The interval in milliseconds between runs of the Remove Slow Tunnels job. Higher values reduce tunnel churn but may keep slow tunnels longer. [Default is 60000 (60s)]")%></td></tr>

<tr class=config><th>router.tunnel.useLegacyPeerSelection={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, the router uses the older peer selection algorithm when building tunnels (prefer fast peers directly, without the multi-tier HighCap → Fast → Active fallback chain). May be useful for troubleshooting peer selection issues. [Default is false. This setting is dynamic and takes effect immediately.]")%></td></tr>

<tr class=config><th>router.tunnelConcurrentBuilds={n}</th></tr>
<tr><td><%=intl._t("When configured, this sets a hard limit for the number of tunnels the router is permitted to build concurrently. By default the router uses the average build time and current outbound bandwidth to determine the optimum build rate. This setting is dynamic and takes effect without restart.")%></td></tr>

<tr class=config><th>router.tunnelGrowthFactor={n}</th></tr>
<tr><td><%=intl._t("Growth factor used by the router's transit tunnel throttle. Higher values make the router accept tunnel build requests more aggressively relative to the 10-minute average. Lower values make it probabalistically reject sooner when tunnel counts are rising rapidly. [Default is 2.0]")%></td></tr>

<tr class=config><th>router.tunnelTestTimeGrowthFactor={n}</th></tr>
<tr><td><%=intl._t("Growth factor for tunnel test time acceptance rate limiting. If the 1-minute average test time exceeds the 1-hour average multiplied by this factor, the router begins probabalistically rejecting. [Default is 1.5]")%></td></tr>

<tr class=config><th>router.updateUnsigned={true|false}</th></tr>
<tr><td><%=intl._t("If you wish to install unsigned (.zip) I2P updates, this should be added to your <code>router.config</code> file unless you have already configured <code>routerconsole.advanced=true</code>, in which case this option is already provisioned. Note: as of I2P+ 0.9.48+, installation of <a href=/configupdate#i2pupdates>unsigned updates</a> is enabled by default.")%></td></tr>

<tr class=config><th>router.updateUnsignedURL={url}</th></tr>
<tr><td><%=intl._t("This setting allows you to configure the update url for the unsigned update feature, if enabled. The url should end with <code>/i2pupdate.zip</code>. Note: do not install unsigned updates unless you trust the source of the update!")%></td></tr>

<tr class=config><th>router.validateRoutersAfter={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting (in minutes) allows you to manually configure how long to wait after startup before RouterInfos in the NetDb are checked for validity, after which point only valid routers will be accepted for inclusion. When the validation occurs, expired RouterInfos and unresponsive peers only accessible via SSU will be removed from the NetDb. [Default is 60 minutes] Note: This setting has no bearing on older routers (older than 0.9.29 by default) which are removed from the NetDb and banned for the router session as soon as a NetDb store is attempted.")%></td></tr>

<tr class=section><th>Tunnel</th></tr>

<tr class=config><th>i2p.tunnel.build.clientBackoff={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Backoff delay in milliseconds between client tunnel build retries. Lower values rebuild failed client tunnels faster. [Default is 50]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.exploratoryBackoff={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Backoff delay in milliseconds between exploratory tunnel build retries. Higher values reduce build request rate during failures; lower values retry faster. [Default is 200]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.firstHopTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Timeout in milliseconds for the first-hop OutNetMessage before firing TunnelBuildFirstHopFailJob. Should be >= requestTimeout for proper sequencing. [Default is 10000 (10 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.gracePeriod={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Grace period in milliseconds to accept late tunnel build replies after the router has given up waiting. Prevents wasting valid tunnel builds that arrive just after timeout. [Default is 60000 (60 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.jobLagLimitTunnel={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Job lag threshold in milliseconds that triggers tunnel build limiting. When router job lag exceeds this value, tunnel build requests are throttled to reduce queue pressure. [Default is 800 (500 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.maxLookupLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Ceiling on concurrent next-hop RouterInfo lookups during tunnel build processing. Slots count distinct next hops, not individual requests: builds sharing a next hop reuse one search. Not cores-scaled; lookups are network-bound waits. [Default is 64 (32 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.maxPendingLookups={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Depth of the queue holding tunnel builds whose next hop is being resolved while all lookup slots are busy. Sized so a full queue drains within the originator's build timeout; entries older than that budget are discarded as stale regardless of depth. [Default is 256]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.maxRequestAge={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum age in milliseconds for tunnel build requests (ElGamal). Requests older than this are rejected as potential replay attacks. Must be >1 hour due to rounding in the protocol. [Default is 3900000 (65 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.maxRequestAgeEcies={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum age in milliseconds for tunnel build requests (ECIES). ECIES timestamps are rounded to minutes so the tolerance is tighter. [Default is 480000 (8 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.maxRequestFuture={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum allowable future skew for tunnel build request timestamps. Requests with timestamps farther in the future than this are rejected as potential replay attacks. [Default is 300000 (5 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.minLookupLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Floor on concurrent next-hop RouterInfo lookups during tunnel build processing. Ensures a minimum level of lookup concurrency even when few tunnels are participating. [Default is 10 (4 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.nextHopLookupTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Timeout in milliseconds for RouterInfo lookup of the next hop during tunnel build processing. If the lookup times out, the build request is rejected. [Default is 8000 (8 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.percentLookupLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Percentage of current participating tunnels used to scale the concurrent lookup limit after startup. The effective limit is clamped between minLookupLimit and maxLookupLimit. [Default is 40 (15 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.requestTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("How long to wait for a tunnel build reply before trying a different pool or different peers. The BuildExecutor adaptively increases this when success rates are low. [Default is 5000 (5s), 10000 (10s) on slow systems]")%></td></tr>

<tr class=config><th>i2p.tunnel.build.targetMin={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum target tunnels per pool before triggering urgent rebuild logic. When the number of good tunnels drops below this threshold, the pool escalates to urgent rebuild mode. [Default is 2]")%></td></tr>

<tr class=config><th>i2p.tunnel.buildRequest.maxConsecutiveFails={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum consecutive client tunnel build timeouts before forcing exploratory tunnels for build reply delivery. Higher values keep the router trying paired tunnels longer; lower values fall back to exploratory sooner. [Default is 3]")%></td></tr>

<tr class=config><th>i2p.tunnel.buildTriesQuantityOverride={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("If exploratory tunnel build success rate falls below 1 in this many attempts, tunnel quantity is reduced. Higher values make quantity reduction less likely. [Default is 12]")%></td></tr>

<tr class=config><th>i2p.tunnel.exploratoryPeer.minActivePeers={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum number of active (non-failing) peers required for normal exploratory peer selection. Below this threshold, selection logic becomes more permissive. [Default is 12]")%></td></tr>

<tr class=config><th>i2p.tunnel.exploratoryPeer.minActivePeersStartup={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum number of active peers required during router startup before restricting exploratory peer selection. During early startup the router is more lenient about peer quality. [Default is 6]")%></td></tr>

<tr class=config><th>i2p.tunnel.exploratoryPeer.minNonfailingPct={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum percentage of non-failing peer profiles required before the router broadens exploratory peer selection. When below this threshold, only the most reliable peers are used. [Default is 15]")%></td></tr>

<tr class=config><th>i2p.tunnel.ghostPeer.cooldownMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Cooldown period in milliseconds before a ghost-marked peer can be promoted into the tunnel peer tiers again. Shorter values return recovered peers to service faster. [Default is 90000 (90 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.ghostPeer.timeoutThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Number of tunnel build timeouts before a peer is marked as a ghost (excluded from tunnel participation). Higher values tolerate more transient failures. [Default is 1]")%></td></tr>

<tr class=config><th>i2p.tunnel.goodDeficitThrottle={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum interval in milliseconds between GOOD-tunnel deficit rebuilds for non-critical pools. Prevents rapid build-retry loops when the pool has enough FAILING tunnels to satisfy the numerical target. [Default is 30000 (30 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.leaseMaxDuration={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum lease duration in milliseconds for published LeaseSets. Lease end dates are capped to this value from now, so peers re-fetch sooner when set shorter than the tunnel lifetime. The gateway still processes messages for the full tunnel lifetime; only the cached LeaseSet on the requesting side expires earlier, triggering a re-fetch of the latest version. Default is auto-computed from i2p.netdb.republishInterval + 60 seconds (6 minutes with standard settings).")%></td></tr>

<tr class=config><th>i2p.tunnel.leasesetBuildMinInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum interval in milliseconds between LeaseSet object builds. Prevents unnecessary LeaseSet object churn on every tunnel add/remove. [Default is 120000 (2 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.lifetime={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Tunnel lifetime in milliseconds. Tunnels expire after this period and are replaced with fresh builds. Lower values increase churn but may improve freshness; higher values reduce build overhead but may accumulate stale tunnels. [Default is 600000 (10 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.maxConcurrentBuildsPerDirection={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of concurrent tunnel builds per direction. Higher values accelerate pool recovery but may overload the network. [Default is 6]")%></td></tr>

<tr class=config><th>i2p.tunnel.participatingThrottle.maxLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of participating tunnel build requests accepted per clean window. Caps acceptance to prevent overload. [Default is 300 (150 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.participatingThrottle.minLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum number of participating tunnel build requests accepted per clean window. Ensures a baseline acceptance rate even when the router is under load. [Default is 80 (40 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.participatingThrottle.percentLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Percentage of current participating tunnels used to scale the participating throttle limits. Higher values allow more build requests relative to tunnel count. [Default is 10]")%></td></tr>

<tr class=config><th>i2p.tunnel.peerSelector.clientCooldownMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Cooldown period in milliseconds for client peer selection. Peers selected for a client tunnel are excluded from selection in other client pools for this duration, ensuring peer diversity. [Default is 15000 (15 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.peerSelector.clientStrategy={s} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Client peer selection strategy: 'default' (balanced, preferred), 'reliability' (prioritise proven peers with high tunnel acceptance ratio), or 'diversity' (lower cooldowns, explores broader peer set). Changes apply dynamically. [Default is 'default']")%></td></tr>

<tr class=config><th>i2p.tunnel.refreshThrottle={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum interval in milliseconds between LeaseSet publishes. Prevents rapid publish storms during tunnel churn. [Default is 120000 (2 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.requestThrottle.burst1sThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Number of tunnel build requests from a single peer in 1 second that triggers an immediate ban. Protects against rapid-fire DoS attacks. [Default is 10]")%></td></tr>

<tr class=config><th>i2p.tunnel.requestThrottle.maxLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of incoming tunnel build requests accepted per peer per clean window. Caps request volume to prevent DoS. [Default is 300]")%></td></tr>

<tr class=config><th>i2p.tunnel.requestThrottle.minLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum number of incoming tunnel build requests accepted per peer per clean window. Prevents starving peers during low-traffic periods. [Default is 10]")%></td></tr>

<tr class=config><th>i2p.tunnel.requestThrottle.percentLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Percentage of participating tunnels used to dynamically scale the per-peer request throttle limit. The effective maxLimit is adjusted based on this percentage of current participating tunnel count. [Default is 20]")%></td></tr>

<tr class=config><th>i2p.tunnel.startupTime={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Startup suppression period in milliseconds. Warnings and tunnel reduction logic are suppressed during initial router startup to avoid premature decisions. [Default is 300000 (5 minutes)]")%></td></tr>

<tr class=config><th>i2p.tunnel.targetBuffer={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Extra tunnels to maintain beyond the configured pool quantity. A positive value keeps spare tunnels ready so the pool doesn't drain when tunnels expire simultaneously. [Default is 0]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.hardLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Hard limit on total tunnel test jobs (queued + active). Prevents runaway test backlogs from causing job queue lag. Once reached, no new tests are scheduled until the count drops. [Default is 128 (96 on slower systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxClientPerPool={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum concurrent tunnel test jobs per client pool. Caps how many client tunnels are tested simultaneously. [Default is 24]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxConcurrent={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of tunnel tests that can execute simultaneously. Caps concurrent test throughput to prevent overwhelming the router. [Default is 64 (32 on slower systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxExploratoryPerPool={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum concurrent tunnel test jobs per exploratory pool. Caps how many exploratory tunnels are tested simultaneously. [Default is 12]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxQueued={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Base adaptive queue limit for tunnel test jobs. The router scales this up/down by 2-3x based on job queue lag and failure rates. [Default is 48 (32 on slower systems)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxTestDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum delay in milliseconds before scheduling a tunnel test. The router will not defer a tunnel test beyond this limit. [Default is 90000 (90 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.maxTestPeriod={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum tunnel test period in milliseconds. Tunnel tests never wait longer than this for a reply, even on high-latency paths. [Default is 50000 (50 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.minTestDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum delay in milliseconds before scheduling a tunnel test. The router will not test a tunnel that was recently tested within this window. [Default is 30000 (30 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.minTestPeriod={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Minimum tunnel test period in milliseconds. Tunnel tests always wait at least this long for a reply before timing out. [Default is 45000 (45 seconds)]")%></td></tr>

<tr class=config><th>i2p.tunnel.testJob.poolCoverageThreshold={f} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Ratio of tunnels tested vs total pool size that triggers pool coverage heuristics. When fewer than this fraction of tunnels have recent test results, the pool prioritises testing over building. [Default is 0.95]")%></td></tr>

<tr class=section><th>Streaming</th></tr>

<tr class=config><th>i2p.streaming.acceptTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum time in milliseconds a received SYN may wait in the accept queue before accept() pulls it. If accept() is delayed (busy hosted server) the connection is refused after this window, so a higher value tolerates brief stalls. The configured value is applied without a restart. [Default is 60000 (60 seconds)]")%></td></tr>

<tr class=config><th>i2p.streaming.answerPings={true|false}</th></tr>
<tr><td><%=intl._t("This tunnel-specific setting allows you to enable or disable replies to pings sent to servers hosted by the router. To disable pings, you must add the line <code>i2p.streaming.answerPings=false</code> to the <i>Custom Options</i> section for the server's configuration in the Tunnel Manager.")%></td></tr>

<tr class=config><th>i2p.streaming.defaultStreamDelayMax={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Default maximum stream delay in milliseconds when no explicit connect timeout is set. [Default is 10000 (10 seconds)]")%></td></tr>

<tr class=config><th>i2p.streaming.destinationCooldownMaxMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Ceiling for the escalating cooldown of a destination that keeps failing. Each repeated connection attempt doubles the wait, starting from <code>i2p.streaming.destinationCooldownMs</code> and stopping at this value. It is also the age past which a destination's failure record is pruned, so a record cannot be dropped while the window it arms is still running. [Default is 300000 (5 minutes)]")%>&nbsp;<%=intl._t("Router-wide: set it in your <code>router.config</code> file, or on the <a href=/configadvanced>Advanced Configuration page</a>. It is not a tunnel option.")%></td></tr>

<tr class=config><th>i2p.streaming.destinationCooldownMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Cooldown period in milliseconds between connection attempts to the same unreachable destination. Prevents hammering unreachable peers. [Default is 5000 (5 seconds)]")%>&nbsp;<%=intl._t("Router-wide: set it in your <code>router.config</code> file, or on the <a href=/configadvanced>Advanced Configuration page</a>. It is not a tunnel option.")%></td></tr>

<tr class=config><th>i2p.streaming.destinationCooldownRefuseMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("How long a connection attempt will wait out a destination's cooldown before refusing instead. If the time left on the cooldown is above this, the connection fails at once, with no SYN sent and no outbound tunnel used; below it the caller waits for the cooldown to expire. A non-positive value always waits, restoring the behaviour of waiting out even a multi-minute cooldown. [Default is 30000 (30 seconds)]")%>&nbsp;<%=intl._t("Router-wide: set it in your <code>router.config</code> file, or on the <a href=/configadvanced>Advanced Configuration page</a>. It is not a tunnel option.")%></td></tr>

<tr class=config><th>i2p.streaming.disconnectTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The TIME-WAIT duration in milliseconds after a streaming connection disconnects, during which late packets are still acknowledged. Increase for high-latency paths where final ACKs may be delayed. [Default is 120000 (2 minutes)]")%></td></tr>

<tr class=config><th>i2p.streaming.dropOverLimit={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Number of times to respond to a throttled destination before silently dropping excess packets. Prevents connection storms from overwhelming the router. [Default is 3]")%></td></tr>

<tr class=config><th>i2p.streaming.enablePongDelay={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, introduces a random pong delay of up to 50ms for all ping-enabled servers hosted by the router. Default is disabled. Applied immediately to new pongs, no restart required.")%></td></tr>

<tr class=config><th>i2p.streaming.initialWindowSize={n}</th></tr>
<tr><td><%=intl._t("Initial congestion window size (in packets) for new streaming connections. A larger window starts connections faster but may cause more retransmissions on congested paths. Set this in a client tunnel's advanced client options to change it for one destination only; the router-wide value is the Tuner's Initial Congestion Window control on the <a href=/tuning>Tuning page</a>. [Default is 128]")%></td></tr>

<tr class=config><th>i2p.streaming.maxConcurrentStreamsPerDest={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Caps how many concurrent streams a single destination may hold, independently of the overall limit in <code>i2p.streaming.maxConcurrentStreams</code>, which bounds all destinations together. Set this to keep one destination from using up every stream: the lower of the two caps applies, and 0 means no per-destination limit. Unlike the Tuner's reactive cap, this is never raised automatically, and a destination refused this often is temporarily prevented from opening more streams. Takes effect within a minute, no restart required. [Default is 0]")%></td></tr>

<tr class=config><th>i2p.streaming.maxConnectTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The upper bound clamp on streaming connect timeout. Prevents per-connection timeouts from exceeding this ceiling. Increase for very high-latency remote access. May be overridden on a per-connection basis by setting the same property in a client tunnel's advanced client options (e.g. the IRC client tunnel defaults to 300000). [Default is 75000 (75 seconds)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxMaxConcurrentStreams={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Upper ceiling for the Tuner's reactive concurrent-stream cap. The router's Tuner automatically adjusts the per-destination concurrent stream limit based on demand, refusals, and router health, but can never raise a destination above its own per-tunnel <code>i2p.streaming.maxConcurrentStreams</code> setting. This value bounds how high the Tuner is allowed to push the override. Increase this if you host high-traffic services and the Tuner cannot scale the cap high enough. [Default is 1024, range 64–8192, restart required]")%></td></tr>

<tr class=config><th>i2p.streaming.maxPingTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum time in milliseconds to wait for a pong reply when pinging a peer. [Default is 300000 (5 minutes)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxPongDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, modifies the maximum additional random pong delay introduced for ping-enabled servers, if <code>i2p.streaming.enablePongDelay</code> is also enabled. Unless explicitly set, the default value of 50ms will be used.")%></td></tr>

<tr class=config><th>i2p.streaming.maxQueueSize={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of pending connections (SYNs and partial packets) in the server accept queue. When full, new SYNs are sent a RESET (the client may retry) rather than silently dropped, which keeps the client informed of the refusal. Set to 0 for no limit of this kind: the queue is then bounded only by a backstop of 16384 pending SYNs, and accept workers are added once it passes a quarter of that rather than a quarter of this number. Takes effect immediately, no restart required. [Default is 4096 (256 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxResendDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The maximum retransmission delay in milliseconds. Retransmit interval will not exceed this value regardless of backoff. Increase to allow longer between retries on congested paths. [Default is 20000 (20s)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxRetransmissions={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of packets retransmitted in one retransmit pass. This is not how many times a packet is resent before the connection is given up: that per-connection limit is <code>i2p.streaming.maxResends</code>, set in a client tunnel's advanced client options. The Tuner owns this value and changes it on the <a href=/tuning>Tuning page</a>; writing it in this file does not change it. [Default is 32]")%></td></tr>

<tr class=config><th>i2p.streaming.maxRTO={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The maximum Retransmission TimeOut in milliseconds after exponential backoff (doubling). Caps how long the sender waits before attempting retransmission during severe congestion. The Tuner owns this value and changes it on the <a href=/tuning>Tuning page</a>; writing it in this file does not change it. [Default is 8000 (8s)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxRtt={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum round-trip time in milliseconds for streaming connections. Caps the computed RTT to prevent pathological timeout values after network disturbances. The Tuner owns this value and changes it on the <a href=/tuning>Tuning page</a>; writing it in this file does not change it. [Default is 10000 (10 seconds)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxSlowStartWindow={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum slow start window size for streaming connections. Caps the congestion window during slow start to prevent overwhelming the network. [Default is 2048 (1024 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.streaming.maxWindowSize={n}</th></tr>
<tr><td><%=intl._t("Maximum congestion window size (in packets) for streaming connections. Caps the maximum throughput of a single stream. Set this in a client tunnel's advanced client options to change it for one destination only; the router-wide value is the Tuner's Streaming max window size control on the <a href=/tuning>Tuning page</a>. [Default is 2048 (1024 on slow systems)]")%></td></tr>

<tr class=config><th>i2p.streaming.minResendDelay={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The minimum retransmission delay in milliseconds. Packets will not be resent faster than this interval. Lower values allow faster recovery on lossy connections. [Default is 100ms]")%></td></tr>

<tr class=config><th>i2p.streaming.tempBanMinutes={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Duration in minutes for a temporary autoban imposed on remote destinations that exceed the stream request thresholds below. Banned destinations are refused all new inbound connections for the ban period. The sweeper re-reads this value every 60 seconds, so it may be changed at runtime via the <a href=/configadvanced>Advanced Configuration page</a>. Set to 0 to disable the autoban entirely. [Default is 5 (5 minutes)]")%></td></tr>

<tr class=config><th>i2p.streaming.tempBanEscalateMaxMinutes={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Ceiling in minutes that a repeat autoban grows to. A destination banned again within six hours is held out for twice the previous ban, doubling from tempBanMinutes up to this value, so a destination that floods us for hours stops being banned and re-admitted every few minutes. Connection-count limits do not escalate, only the SYN flood and refusal gates. The sweeper re-reads this value every 60 seconds. Set it at or below tempBanMinutes to turn escalation off. [Default is 30 (30 minutes)]")%></td></tr>

<tr class=config><th>i2p.streaming.tempBanRefusals={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of inbound SYN refusals from a single remote destination within a rolling window before the autoban is triggered. The refusal counter decays by half every 60 seconds (rather than resetting), so isolated bursts fade while sustained floods accumulate. [Default is 100]")%></td></tr>

<tr class=config><th>i2p.streaming.tempBanSynBurst={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of inbound SYNs permitted from a single remote destination within the <code>tempBanSynRate</code> window before a burst strike is recorded. One strike only logs a warning; <code>tempBanStrikes</code> strikes from different burst windows within 60 seconds trigger the autoban. This multi-strike gate lets a legitimate page-load burst through while still catching sustained connection floods that would otherwise overwhelm the refusal counter. [Default is 40]")%></td></tr>

<tr class=config><th>i2p.streaming.tempBanSynRate={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Time window in milliseconds for the SYN burst check. If more than <code>tempBanSynBurst</code> SYNs are received from a single destination within this window, a burst strike is recorded; <code>tempBanStrikes</code> strikes from different burst windows within 60 seconds trigger an autoban. [Default is 1000 (1 second)]")%></td></tr>

<tr class=config><th>i2p.streaming.synAckRefusalBan={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Number of inbound handshakes refused to a single destination within one hour, because its previous SYN-ACK went unanswered, before the destination is held out outright for an hour. The refusal itself is a per-packet decision that the peer's own retries keep renewing, so without this a peer whose return path is down is refused forever. Set to 0 to disable this gate. [Default is 200]")%></td></tr>

<tr class=section><th>NetDb</th></tr>

<tr class=config><th>i2p.netdb.proactiveRepublishThreshold={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Threshold in milliseconds for proactive LeaseSet republish. If a lease is expiring within this window, the LeaseSet is republished immediately rather than waiting for the next periodic cycle. [Default is 180000 (3 minutes)]")%></td></tr>

<tr class=config><th>i2p.netdb.republishInterval={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Interval in milliseconds between automated LeaseSet republishes. Higher values reduce netdb traffic but may cause stale lease info. [Default is 300000 (5 minutes)]")%></td></tr>

<tr class=section><th>I2CP</th></tr>

<tr class=config><th>i2cp.disableLoopback={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, disables local-local loopback delivery and forces all traffic through tunnels (outbound tunnel → network → inbound tunnel → local destination). Useful for testing tunnel routing behavior when the source and destination are on the same router. [Disabled by default]")%></td></tr>

<tr class=config><th>i2cp.maxSessions={n}</th></tr>
<tr><td><%=intl._t("The maximum number of simultaneous I2CP client sessions the router will accept. [Default is 16384 (4096 on slow systems), used as 2048 at most]")%></td></tr>

<tr class=section><th>I2NP</th></tr>

<tr class=config><th>i2np.blockMyCountry={true|false}</th></tr>
<tr><td><%=intl._t("This setting, when set to true, will block direct communication from all routers in your own country and add them to your banlist until your router restarts. [Default is false, or true if router is in hidden mode]")%></td></tr>

<tr class=config><th>i2np.udp.disablePeerTest={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting permits disabling SSU tests to determine if your router is firewalled and can be enabled for routers that are definitely not firewalled but are experiencing intermittent firewalling issues. In the event that testing is disabled, both SSU and NTCP should report your current public ip address on <a href=/info>the router info page</a>. [Restart required]")%></td></tr>

<tr class=config><th>i2np.udp.preferred={true|false|always}</th></tr>
<tr><td><%=intl._t("This setting determines which transport takes priority when communicating with peers. By default, NTCP is favored over UDP (SSU). By setting the value to true, UDP will be favored unless a pre-existing NTCP connection exists; when set to always, UDP will always be used regardless of any pre-existing NTCP connection. [Default is false]")%></td></tr>

<tr class=section><th>EepGet</th></tr>

<tr class=config><th>eepget.connectTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The connect timeout in milliseconds for eepget HTTP requests (time to wait for initial response headers). Increase for high-latency remote access scenarios. [Default is 90000 (90s)]")%></td></tr>

<tr class=config><th>eepget.defaultRetries={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Default number of retries for eepget when the <code>-n</code> flag is not specified. [Default is 10]")%></td></tr>

<tr class=config><th>eepget.inactivityTimeout={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("The inactivity timeout in milliseconds for eepget transfers (max idle time during data phase). Increase for slow connections experiencing stalls. [Default is 300000 (5min)]")%></td></tr>

<tr class=config><th>eepget.maxCompleteFails={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of consecutive zero-data transfer failures before eepget gives up, even if retries remain. Increase if transfers fail without receiving any data. [Default is 20]")%></td></tr>

<tr class=config><th>eepget.retryDelayMs={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Fixed delay in milliseconds between eepget retry attempts. Use -1 for a jittered delay (base 5s plus up to 10s of jitter) to spread load on a flaky source. Values of 0 cause an immediate retry. [Default is -1]")%></td></tr>

<tr class=config><th>eepget.useDNSOverHTTPS={true|false}</th></tr>
<tr><td><%=intl._t("When enabled, eepget resolves hostnames for HTTPS fetches via DNS-over-HTTPS, protecting lookups from local snooping. Bypassed when fetching through a proxy or when the host is an IP address. [Default is true]")%></td></tr>

<tr class=section><th>I2PSnark</th></tr>

<tr class=config><th>i2psnark.banDiscardPeriod={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting defines the duration in minutes of the ban applied to peers with an excessive discard ratio. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is 60, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.banDiscardRatio={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, bans peers that cancel most of what they request. Once a peer has requested and cancelled at least 5 MB in total, a cancel ratio above 90% of the bytes it requested gets the peer banned (rejected on both incoming and outgoing connections) for <code>i2psnark.banDiscardPeriod</code> minutes. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is true, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.clientId={random|i2psnark|Vuze|BiglyBT|Transmission|KTorrent|Deluge|qBittorrent|libtorrent|Tixati} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting controls client identity spoofing: the tracker peer ID and User-Agent, the BitTorrent handshake peer ID, the extension handshake client name, and web seed fetches all present as the selected well-known client instead of I2PSnark. In multi-destination mode each destination pool is assigned its own random client by default; in single-destination mode I2PSnark identifies as itself unless a client name or \"random\" is set. Set to \"random\" to force random selection in all modes, \"i2psnark\" to keep the classic identity even in multi-destination mode, or to a client name to always impersonate that client. Version strings are pinned to current upstream releases and are consistent across the peer ID, User-Agent and extension handshake. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is random per pool in multi-destination mode; applies to torrents started afterwards]")%></td></tr>

<tr class=config><th>i2psnark.clientIds={name1,name2,...} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting optionally restricts the clients chosen by random selection for <code>i2psnark.clientId</code> to a comma-separated subset of known client names; unknown names are ignored and an empty value selects from all supported clients. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is unset, applies to torrents started afterwards]")%></td></tr>

<tr class=config><th>i2psnark.destCycle={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, periodically restarts all running torrents so their destinations rotate to fresh identities, breaking long-lived linkage between the router's IP address and the torrents' destinations at trackers and in the DHT. The cycle runs every 3 hours plus a random delay of 1 to 60 minutes, is skipped while any torrent is actively downloading, and restarts only the torrents that were running. Destinations are temporary and change on every restart anyway; this extends that to within a run. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is true, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.maxConcurrentChecks={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting defines the maximum number of torrents whose storage is checked at the same time, when several torrents start or are rechecked together, bounding the disk I/O storm on startup or after a crash. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is 4, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.maxFilesPerTorrent={n}</th></tr>
<tr><td><%=intl._t("This setting allows configuration of the maximum number of files per torrent I2PSnark will permit, when downloading or creating a torrent. Note that substantially increasing this value from the default of 2000 files may require additional configuration on the host system to increase the maximum number of open files the operating system will permit (e.g. <code>ulimit -n</code> on Linux). To change, add to I2PSnark's configuration file <code>i2psnark.config</code> or set on the I2PSnark configuration page; applies to torrents added afterwards.")%></td></tr>

<tr class=config><th>i2psnark.maxLogMessages={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting defines the maximum number of messages kept in the I2PSnark web interface message area. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is 50, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.preallocateFiles={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, preallocates the full file sizes on disk when a download starts, to reduce fragmentation. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is true, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.privatetrackers={tracker1,tracker2,...}</th></tr>
<tr><td><%=intl._t("This setting defines a comma-separated list of tracker announce URLs treated as private trackers; torrents using them are not shared with other peers via DHT or PEX. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.shouldPadFiles={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting, when enabled, adds BEP 47 padding files to new torrents created by I2PSnark, so each file except the last ends on a piece boundary. Downloading and verifying padded torrents is unaffected. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is false; the configuration file is re-read every 30 seconds and changed settings are applied without a restart]")%></td></tr>

<tr class=config><th>i2psnark.smartSort={true|false}</th></tr>
<tr><td><%=intl._t("This setting, when enabled, sorts torrent names using the configured language for correct alphabetical order. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is false, restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.tempDir={/path/to/tempdir} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to a directory path, incomplete downloads are written to a staging folder in this directory instead of the data directory, and each file is copied into the data directory only when all of its pieces have been downloaded. This is useful for keeping partial downloads off the main data volume (for example on a separate, faster or less heavily used disk). The staging directory must have enough free space to hold the largest in-progress downloads. When unset or empty, downloads are written directly to the data directory as before. To change, add to I2PSnark's configuration file <code>i2psnark.config</code> or set on the I2PSnark configuration page; applies to torrents added afterwards. [Disabled by default]")%></td></tr>

<tr class=config><th>i2psnark.trackers={name1,url1,name2,url2,...}</th></tr>
<tr><td><%=intl._t("This setting defines comma-separated name,url pairs for the default tracker list shown for new torrents, overriding the built-in list. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Restart of I2PSnark required]")%></td></tr>

<tr class=config><th>i2psnark.verifyThreads={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("This setting defines the number of worker threads used to verify pieces in parallel during a full storage check of a single torrent, e.g. when resuming or rechecking. When unset, the thread count scales with the CPU count, at least 4. To change, add to I2PSnark's configuration file <code>i2psnark.config</code>. [Default is max(cores / 4, 4); read per check, so no restart required]")%></td></tr>

<tr class=section><th><%=intl._t("miscellaneous")%></th></tr>

<tr class=config><th>desktopgui.enabled={true|false}</th></tr>
<tr><td><%=intl._t("If set to true, this option will place an icon in the system tray / notification area, with basic service control options. [Disabled by default]")%></td></tr>

<tr class=config><th>i2p.vmCommSystem={true|false}</th></tr>
<tr><td><%=intl._t("When set to true, I2P runs without network connectivity, which is helpful if you are constantly restarting the router to test code updates as this prevents network disruption.")%></td></tr>

<tr class=config><th>logger.groupReadable={true|false} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("When set to true, the current log file and any rotated archives are made readable and writable by the group that the router runs under (mode 660), so that users who are members of that group can inspect the logs. The files are never made world-readable. [Default is false]")%></td></tr>

<tr class=config><th>profileOrganizer.maxProfiles={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum number of peer profiles to retain in memory. Older, inactive profiles are expired first when this limit is reached. Values below 100 are clamped to 100. [Default is 8000, or 800 on slow systems]")%></td></tr>

<tr class=config><th>profileOrganizer.maxRouterInfoAgeHours={n} <span class=plus>I2P+</span></th></tr>
<tr><td><%=intl._t("Maximum age of a RouterInfo (in hours) for a peer to be considered selectable for tunnel building. Peers with RouterInfos older than this threshold are excluded from selection unless they have an active connection. This is particularly relevant for floodfill routers that do not actively explore the NetDB, as their RouterInfos may become stale without periodic refresh. [Default is 2]")%></td></tr>

<tr class=config><th>profileOrganizer.minFastPeers={n}</th></tr>
<tr><td><%=intl._t("Minimum number of peers to retain in the fast tier during profile reorganization. A higher value ensures more peers are available for tunnel building, at the cost of potentially including slower peers. If more than 3000 routers are known, the default scales to <code>knownRouters / 15</code>. [Default is 1000]")%></td></tr>

<tr class=config><th>profileOrganizer.minHighCapacityPeers={n}</th></tr>
<tr><td><%=intl._t("Minimum number of peers to retain in the high-capacity tier. These are the peers with the highest measured throughput and greatest ability to relay traffic. If more than 3000 routers are known, the default scales to <code>knownRouters / 15</code>. [Default is 1000]")%></td></tr>

<tr class=config id=ntpserverconfig><th>time.sntpServerList={server1,server2}</th></tr>
<tr><td><%=intl._t("This setting permits the configuration of alternative NTP servers required to ensure that your router maintains accurate clock time. [Default is 0.pool.ntp.org,1.pool.ntp.org,2.pool.ntp.org]")%></td></tr>

</table>

</div>
</div>
<script src=/js/toggleElements.js></script>
<script nonce="<%=cspNonce%>">setupToggles("#configinfo tr.config", "#configinfo tr:not(.config):not(.section)", "table-row");</script>
<noscript><style>#configinfo tr.config th{cursor:default}#configinfo tr.config th::after{display:none!important}#configinfo td{border-bottom-width:1px!important}</style></noscript>
</body>
</html>
