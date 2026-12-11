package org.rrd4j.core.timespec;

import java.awt.*;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import javax.swing.*;
import org.rrd4j.core.Util;

/**
 * <p>
 * Small swing-based utility to convert timestamps (seconds since epoch) to readable dates and vice
 * versa. Supports at-style time specification (like "now-2d", "noon yesterday") and other
 * human-readable data formats:
 *
 * <ul>
 *   <li>MM/dd/yy HH:mm:ss
 *   <li>dd.MM.yy HH:mm:ss
 *   <li>dd.MM.yy HH:mm:ss
 *   <li>MM/dd/yy HH:mm
 *   <li>dd.MM.yy HH:mm
 *   <li>yy-MM-dd HH:mm
 *   <li>MM/dd/yy
 *   <li>dd.MM.yy
 *   <li>yy-MM-dd
 *   <li>HH:mm MM/dd/yy
 *   <li>HH:mm dd.MM.yy
 *   <li>HH:mm yy-MM-dd
 *   <li>HH:mm:ss MM/dd/yy
 *   <li>HH:mm:ss dd.MM.yy
 *   <li>HH:mm:ss yy-MM-dd
 * </ul>
 *
 * The current timestamp is displayed in the title bar :)
 */
public class Epoch extends JFrame {
    /** <p>Supported formats */
    private final String[] supportedFormats = {
        "MM/dd/yy HH:mm:ss",
        "dd.MM.yy HH:mm:ss",
        "yy-MM-dd HH:mm:ss",
        "MM/dd/yy HH:mm",
        "dd.MM.yy HH:mm",
        "yy-MM-dd HH:mm",
        "MM/dd/yy",
        "dd.MM.yy",
        "yy-MM-dd",
        "HH:mm MM/dd/yy",
        "HH:mm dd.MM.yy",
        "HH:mm yy-MM-dd",
        "HH:mm:ss MM/dd/yy",
        "HH:mm:ss dd.MM.yy",
        "HH:mm:ss yy-MM-dd"
    };

    /** <p>One lenient parser per entry of supportedFormats, tried in order when parsing input. */
    private final SimpleDateFormat[] parsers = new SimpleDateFormat[supportedFormats.length];
    /** <p>Help text */
    private final String helpText;

    /** <p>Top label */
    private final JLabel topLabel = new JLabel("Enter timestamp or readable date:");
    /** <p>Input field */
    private final JTextField inputField = new JTextField(25);
    /** <p>Convert button */
    private final JButton convertButton = new JButton("Convert");
    /** <p>Help button */
    private final JButton helpButton = new JButton("Help");

    /**
     * <p>Format pattern for the output date. ROOT: the {@code EEE} weekday name is
     * English, like every input format the help text offers, and a default of
     * another calendar (Thai Buddhist, Hijra) reads the digits back as a
     * different year.
     */
    private final SimpleDateFormat OUTPUT_DATE_FORMAT =
            new SimpleDateFormat("MM/dd/yy HH:mm:ss EEE", Locale.ROOT);

    /** <p>Starts the epoch converter window. */
    private Epoch() {
        super("Epoch");
        for (int i = 0; i < parsers.length; i++) {
            String format = supportedFormats[i];
            // ROOT: every listed pattern is numeric, and a default of another
            // calendar (Thai Buddhist, Hijra) reads "26-11-30" as a different
            // year than the one the user typed
            parsers[i] = new SimpleDateFormat(format, Locale.ROOT);
            parsers[i].setLenient(true);
        }
        StringBuilder tooltipBuff = new StringBuilder("<html><b>Supported input formats:</b><br>");
        for (String supportedFormat : supportedFormats) {
            tooltipBuff.append(supportedFormat).append("<br>");
        }
        tooltipBuff.append("<b>AT-style time specification</b><br>");
        tooltipBuff.append("timestamp<br><br>");
        tooltipBuff.append(
                "Copyright (c) 2013-2020 The RRD4J Authors. Copyright (c) 2001-2005 Sasa Markovic"
                        + " and Ciaran Treanor. Copyright (c) 2013 The OpenNMS Group, Inc. Licensed"
                        + " under the Apache License, Version 2.0.</html>");
        helpText = tooltipBuff.toString();
        constructUI();
        Timer timer = new Timer(1000, e -> showTimestamp());
        timer.start();
    }

    /** <p>Builds the converter's text fields and buttons. */
    private void constructUI() {
        JPanel c = (JPanel) getContentPane();
        c.setLayout(new BorderLayout(3, 3));
        c.add(topLabel, BorderLayout.NORTH);
        c.add(inputField, BorderLayout.WEST);
        c.add(convertButton, BorderLayout.CENTER);
        convertButton.setToolTipText(helpText);
        convertButton.addActionListener(e -> convert());
        c.add(helpButton, BorderLayout.EAST);
        helpButton.addActionListener(
                e ->
                        JOptionPane.showMessageDialog(
                                helpButton,
                                helpText,
                                "Epoch Help",
                                JOptionPane.INFORMATION_MESSAGE));
        inputField.requestFocus();
        getRootPane().setDefaultButton(convertButton);
        setResizable(false);
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        pack();
        centerOnScreen();
        setVisible(true);
    }

    /** <p>Places the window in the middle of the screen. */
    private void centerOnScreen() {
        Toolkit t = Toolkit.getDefaultToolkit();
        Dimension screenSize = t.getScreenSize();
        Dimension frameSize = getPreferredSize();
        double x = (screenSize.getWidth() - frameSize.getWidth()) / 2;
        double y = (screenSize.getHeight() - frameSize.getHeight()) / 2;
        setLocation((int) x, (int) y);
    }

    /** <p>Converts the entered epoch or date and shows the result. */
    private void convert() {
        String time = inputField.getText().trim();
        if (time.length() > 0) {
            // try simple timestamp
            try {
                long timestamp = Long.parseLong(time);
                Date date = new Date(timestamp * 1000L);
                formatDate(date);
            } catch (NumberFormatException nfe) {
                // failed, try as a date
                try {
                    inputField.setText(Long.toString(parseDate(time)));
                } catch (Exception e) {
                    inputField.setText("Could not convert, sorry");
                }
            }
        }
    }

    /** <p>Shows the current time as an epoch value. */
    private void showTimestamp() {
        long timestamp = Util.getTime();
        setTitle(timestamp + " seconds since epoch");
    }

    /**
     * <p>Writes a date into the epoch field.
     *
     * @param date the date to show
     */
    private synchronized void formatDate(Date date) {
        inputField.setText(OUTPUT_DATE_FORMAT.format(date));
    }

    /**
     * <p>Reads a date from the text field.
     *
     * @param time the text to parse
     * @return the epoch seconds it names
     */
    private synchronized long parseDate(String time) {
        for (SimpleDateFormat parser : parsers) {
            try {
                return Util.getTimestamp(parser.parse(time));
            } catch (ParseException e) { /* ignored */ }
        }
        return new TimeParser(time).parse().getTimestamp();
    }

    /**
     * <p>Main method which runs this utility.
     *
     * @param args Not used; the timestamp is read from stdin.
     */
    public static void main(String[] args) {
        new Epoch();
    }
}
