package net.i2p.router.client;
/*
 * free (adj.): unencumbered; not under the control of others
 * Written by jrandom in 2003 and released into the public domain
 * with no warranty of any kind, either expressed or implied.
 * It probably won't make your computer catch on fire, or eat
 * your children, but it might.  Use at your own risk.
 *
 */

import net.i2p.data.Destination;
import net.i2p.data.i2cp.AbuseReason;
import net.i2p.data.i2cp.AbuseSeverity;
import net.i2p.data.i2cp.I2CPMessageException;
import net.i2p.data.i2cp.ReportAbuseMessage;
import net.i2p.data.i2cp.SessionId;
import net.i2p.router.JobImpl;
import net.i2p.router.RouterContext;
import net.i2p.util.Log;

/**
 * <p>Async job to send an abuse message to the client.
 *
 */
class ReportAbuseJob extends JobImpl {
    /** <p>Log for this job. */
    private final Log _log;
    /** <p>Client connection to send the abuse report to. */
    private final ClientConnectionRunner _runner;
    /** <p>Destination being reported for abuse. */
    private final Destination _dest;
    /** <p>Description of the abuse reason. */
    private final String _reason;
    /** <p>Severity level of the abuse report. */
    private final int _severity;

    /**
     * <p>Create abuse report.
     *
     * @param context the router context, whose log manager supplies this job's logger
     * @param runner the client connection the report will be sent to
     * @param dest the destination being reported, used to look up the session to report to
     * @param reason the human-readable description of the abuse
     * @param severity the numeric abuse severity level to report, 0-255
     */
    public ReportAbuseJob(RouterContext context, ClientConnectionRunner runner,
                          Destination dest, String reason, int severity) {
        super(context);
        _log = context.logManager().getLog(ReportAbuseJob.class);
        _runner = runner;
        _dest = dest;
        _reason = reason;
        _severity = severity;
    }
/** <p>Return the name. */

    public String getName() { return "Report Abuse to Client"; }
/** <p>Execute the job. */

    public void runJob() {
        if (_runner.isDead()) return;
        AbuseReason res = new AbuseReason();
        res.setReason(_reason);
        AbuseSeverity sev = new AbuseSeverity();
        sev.setSeverity(_severity);
        ReportAbuseMessage msg = new ReportAbuseMessage();
        msg.setReason(res);
        SessionId id = _runner.getSessionId(_dest.calculateHash());
        if (id == null)
            return;
        msg.setSessionId(id);
        msg.setSeverity(sev);
        try {
            _runner.doSend(msg);
        } catch (I2CPMessageException ime) {
            _log.error("Error reporting abuse", ime);
        }
    }
}
