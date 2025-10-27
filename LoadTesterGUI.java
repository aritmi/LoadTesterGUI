import javax.net.ssl.*;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class LoadTesterGUI extends JFrame {
    // UI
    private JTextField urlField, pathField, hostHeaderField;
    private JSpinner threadsSpinner, totalSpinner, durationSpinner, timeoutSpinner;
    private JComboBox<String> httpVersionBox;
    private JCheckBox followRedirectsBox, ignoreTlsBox, sendHostHeaderBox, headMethodBox;
    private JButton startBtn, stopBtn;
    private JProgressBar progressBar;
    private JLabel sentLbl, okLbl, failLbl, rpsLbl, etaLbl, statusLbl;
    private JTextArea logArea;

    // Runner
    private ExecutorService workers;
    private ScheduledExecutorService scheduler;
    private HttpClient client;
    private Semaphore inflight;
    private final AtomicLong sent = new AtomicLong(0);
    private final AtomicLong ok = new AtomicLong(0);
    private final AtomicLong fail = new AtomicLong(0);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile long endNs = 0L;
    private volatile double targetRps = 0.0;
    private volatile long totalRequests = 0L;

    public LoadTesterGUI() {
        super("HTTP Load Tester (HEAD/GET, Single-File, Swing)");
        setDefaultCloseOperation(EXIT_ON_CLOSE);
        setLayout(new BorderLayout());
        setMinimumSize(new Dimension(980, 640));

        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(new EmptyBorder(12, 12, 12, 12));
        GridBagConstraints c = new GridBagConstraints();
        c.insets = new Insets(6, 6, 6, 6);
        c.fill = GridBagConstraints.HORIZONTAL;

        // Voreinstellung: deine Problem-Domain & HEAD-Methode aktiv
        urlField  = new JTextField("https://shahdeshgh.ir");
        pathField = new JTextField("/");                 // z.B. /health
        hostHeaderField = new JTextField("");

        threadsSpinner  = new JSpinner(new SpinnerNumberModel(100, 1, 1000, 1));
        totalSpinner    = new JSpinner(new SpinnerNumberModel(500000, 1, 500000, 100));
        durationSpinner = new JSpinner(new SpinnerNumberModel(7200, 1, 24*3600, 10));
        timeoutSpinner  = new JSpinner(new SpinnerNumberModel(20, 1, 300, 1)); // Sek.

        httpVersionBox = new JComboBox<>(new String[]{"AUTO", "HTTP_1_1", "HTTP_2"});
        // Standard: keine Redirects, HEAD statt GET
        followRedirectsBox = new JCheckBox("Weiterleitungen folgen", false);
        headMethodBox      = new JCheckBox("HEAD statt GET (ohne Body)", true);
        ignoreTlsBox       = new JCheckBox("TLS-Zertifikats- & Hostname-Checks ignorieren (nur Test!)", false);
        sendHostHeaderBox  = new JCheckBox("Custom Host-Header senden");
        sendHostHeaderBox.addActionListener(e -> hostHeaderField.setEnabled(sendHostHeaderBox.isSelected()));
        hostHeaderField.setEnabled(false);

        int row = 0;
        addRow(form, c, row++, "Basis-URL (mit http/https):", urlField);
        addRow(form, c, row++, "Pfad (z. B. /, /health):",     pathField);
        addRow(form, c, row++, "Threads / Concurrency (≤1000):", threadsSpinner);
        addRow(form, c, row++, "Total Requests (≤500000):",    totalSpinner);
        addRow(form, c, row++, "Duration (Sekunden):",         durationSpinner);
        addRow(form, c, row++, "Request-Timeout (Sek.):",      timeoutSpinner);
        addRow(form, c, row++, "HTTP-Version:",                httpVersionBox);
        addRow(form, c, row++, "",                             headMethodBox);
        addRow(form, c, row++, "",                             followRedirectsBox);
        addRow(form, c, row++, "",                             ignoreTlsBox);
        addRow(form, c, row++, "",                             sendHostHeaderBox);
        addRow(form, c, row++, "Custom Host-Header:",          hostHeaderField);

        startBtn = new JButton(new AbstractAction("Start") { @Override public void actionPerformed(ActionEvent e) { onStart(); }});
        stopBtn  = new JButton(new AbstractAction("Stop")  { @Override public void actionPerformed(ActionEvent e) { onStop();  }});
        stopBtn.setEnabled(false);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        buttons.add(startBtn);
        buttons.add(stopBtn);

        sentLbl = new JLabel("Sent: 0");
        okLbl   = new JLabel("OK: 0");
        failLbl = new JLabel("Fail: 0");
        rpsLbl  = new JLabel("Target RPS: 0");
        etaLbl  = new JLabel("ETA: --");
        statusLbl = new JLabel("Status: idle");

        progressBar = new JProgressBar(0, 1000);
        progressBar.setValue(0);
        progressBar.setStringPainted(true);

        JPanel stats = new JPanel(new GridLayout(2, 4, 8, 8));
        stats.add(sentLbl); stats.add(okLbl); stats.add(failLbl); stats.add(rpsLbl);
        stats.add(etaLbl);  stats.add(statusLbl); stats.add(new JLabel()); stats.add(new JLabel());

        JPanel north = new JPanel(new BorderLayout(0, 10));
        north.add(form, BorderLayout.CENTER);
        north.add(buttons, BorderLayout.SOUTH);

        add(north, BorderLayout.NORTH);
        add(progressBar, BorderLayout.CENTER);
        add(stats, BorderLayout.SOUTH);

        logArea = new JTextArea();
        logArea.setEditable(false);
        logArea.setMargin(new Insets(8, 8, 8, 8));
        add(new JScrollPane(logArea,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED), BorderLayout.EAST);

        pack();
        setLocationRelativeTo(null);
    }

    private static void addRow(JPanel p, GridBagConstraints c, int row, String label, JComponent comp) {
        c.gridx = 0; c.gridy = row; c.weightx = 0;
        if (label != null && !label.isEmpty()) p.add(new JLabel(label), c);
        c.gridx = 1; c.gridy = row; c.weightx = 1; p.add(comp, c);
    }

    // Trust-ALL SSLContext + Hostname-Check aus (EndpointIdentificationAlgorithm null)
    private static SSLContext trustAllSslContext() throws NoSuchAlgorithmException, KeyManagementException {
        TrustManager[] trustAll = new TrustManager[]{ new X509TrustManager() {
            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {}
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {}
        }};
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, trustAll, new SecureRandom());
        return sc;
    }

    private HttpClient buildClient(boolean ignoreTls, String httpVersion, boolean followRedirects, int timeoutSec) {
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(timeoutSec));
        switch (httpVersion) {
            case "HTTP_1_1" -> b.version(HttpClient.Version.HTTP_1_1);
            case "HTTP_2"   -> b.version(HttpClient.Version.HTTP_2);
            default         -> {} // AUTO
        }
        b.followRedirects(followRedirects ? HttpClient.Redirect.NORMAL : HttpClient.Redirect.NEVER);

        if (ignoreTls) {
            try {
                SSLContext sc = trustAllSslContext();
                SSLParameters params = new SSLParameters();
                params.setEndpointIdentificationAlgorithm(null); // Hostname-Check aus
                b.sslContext(sc);
                b.sslParameters(params);
            } catch (Exception e) {
                logStatic("WARN: TLS-Bypass konnte nicht gesetzt werden: " + e.getMessage());
            }
        }
        return b.build();
    }

    private void onStart() {
        if (running.get()) return;

        String base = urlField.getText().trim();
        String path = pathField.getText().trim();
        if (path.isEmpty()) path = "/";
        if (!(base.startsWith("http://") || base.startsWith("https://"))) {
            JOptionPane.showMessageDialog(this, "Bitte Basis-URL mit http:// oder https:// angeben.",
                    "Ungültige URL", JOptionPane.WARNING_MESSAGE);
            return;
        }

        int threads = (int) threadsSpinner.getValue();
        long reqs   = ((Number) totalSpinner.getValue()).longValue();
        int durSec  = (int) durationSpinner.getValue();
        int timeoutSec = (int) timeoutSpinner.getValue();
        String httpVer = (String) httpVersionBox.getSelectedItem();
        boolean follow = followRedirectsBox.isSelected();
        boolean ignoreTls = ignoreTlsBox.isSelected();
        boolean sendHost = sendHostHeaderBox.isSelected();
        boolean useHead  = headMethodBox.isSelected();
        String hostHdr = hostHeaderField.getText().trim();

        if (threads < 1 || threads > 1000) { msg("Threads müssen 1..1000 sein."); return; }
        if (reqs < 1 || reqs > 500_000L)    { msg("Total Requests müssen 1..500000 sein."); return; }
        if (durSec < 1)                     { msg("Duration (Sekunden) muss ≥ 1 sein."); return; }
        if (sendHost && hostHdr.isEmpty())  { msg("Host-Header ist leer, bitte ausfüllen oder Option abwählen."); return; }

        setInputsEnabled(false);
        running.set(true);
        sent.set(0); ok.set(0); fail.set(0);
        totalRequests = reqs;
        targetRps = Math.max(1.0, Math.ceil((double) reqs / (double) durSec));
        rpsLbl.setText("Target RPS: " + (long) targetRps);
        statusLbl.setText("Status: running");
        progressBar.setValue(0);
        progressBar.setMaximum(1000);

        client = buildClient(ignoreTls, Optional.ofNullable(httpVer).orElse("AUTO"), follow, timeoutSec);

        inflight = new Semaphore(threads);
        workers = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "worker-" + r.hashCode());
            t.setDaemon(true);
            return t;
        });
        scheduler = Executors.newScheduledThreadPool(2);

        long startNs = System.nanoTime();
        endNs = startNs + durSec * 1_000_000_000L;

        String fullUrl = base.endsWith("/") ? base.substring(0, base.length()-1) + path : base + path;
        msg("Start: " + fullUrl + " | threads=" + threads + " total=" + reqs + " duration=" + durSec +
                "s targetRps≈" + (long)targetRps + " http=" + httpVer +
                (useHead ? " METHOD=HEAD" : " METHOD=GET") +
                (ignoreTls ? " TLS-IGNORE" : "") + (follow ? " REDIR" : " NO-REDIR") +
                (sendHost ? " Host=" + hostHdr : "") );

        final String finalUrl = fullUrl;
        final boolean finalSendHost = sendHost;
        final String finalHostHdr = hostHdr;
        final int finalTimeout = timeoutSec;
        final boolean finalUseHead = useHead;

        Runnable tick = () -> {
            if (!running.get()) return;

            long now = System.nanoTime();
            if (now >= endNs || sent.get() >= totalRequests) { onStop(); return; }

            long toSend = (long) targetRps;
            for (int i = 0; i < toSend; i++) {
                long current = sent.incrementAndGet();
                if (current > totalRequests) break;

                try { inflight.acquire(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }

                workers.submit(() -> {
                    try {
                        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(finalUrl))
                                .timeout(Duration.ofSeconds(finalTimeout))
                                .header("User-Agent", "LoadTesterGUI/1.0")
                                .header("Accept", "*/*")
                                .header("Connection", "keep-alive");

                        if (finalSendHost) rb.header("Host", finalHostHdr);

                        if (finalUseHead) {
                            rb.method("HEAD", HttpRequest.BodyPublishers.noBody());
                        } else {
                            rb.GET();
                        }

                        HttpRequest req = rb.build();
                        // Body wird verworfen – nichts wird „geöffnet“/gerendert
                        HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());
                        int sc = resp.statusCode();
                        if (sc >= 200 && sc < 400) ok.incrementAndGet();
                        else fail.incrementAndGet();
                    } catch (Exception ex) {
                        fail.incrementAndGet();
                    } finally {
                        inflight.release();
                    }
                });
            }

            long s = sent.get(), o = ok.get(), f = fail.get();
            int pct = (int) Math.min(1000L, (s * 1000L) / Math.max(1L, totalRequests));
            long remain = Math.max(0L, totalRequests - s);
            long etaSec = (long) Math.ceil(remain / Math.max(1.0, targetRps));
            SwingUtilities.invokeLater(() -> {
                sentLbl.setText("Sent: " + s);
                okLbl.setText("OK: " + o);
                failLbl.setText("Fail: " + f);
                progressBar.setValue(pct);
                etaLbl.setText("ETA: " + etaSec + "s");
            });
        };

        scheduler.scheduleAtFixedRate(tick, 0, 1, TimeUnit.SECONDS);
        scheduler.schedule(() -> { if (running.get()) onStop(); }, durSec + 30L, TimeUnit.SECONDS);
    }

    private void onStop() {
        if (!running.getAndSet(false)) return;

        statusLbl.setText("Status: stopping…");
        if (scheduler != null) scheduler.shutdownNow();
        if (workers != null) {
            workers.shutdown();
            try { workers.awaitTermination(60, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        long s = sent.get(), o = ok.get(), f = fail.get();
        SwingUtilities.invokeLater(() -> {
            setInputsEnabled(true);
            statusLbl.setText("Status: idle");
            etaLbl.setText("ETA: --");
            progressBar.setValue((int) Math.min(1000L, (s * 1000L) / Math.max(1L, totalRequests)));
        });
        msg(String.format("Stop. Sent=%d OK=%d Fail=%d", s, o, f));
    }

    private void setInputsEnabled(boolean enabled) {
        urlField.setEnabled(enabled);
        pathField.setEnabled(enabled);
        hostHeaderField.setEnabled(enabled && sendHostHeaderBox.isSelected());
        threadsSpinner.setEnabled(enabled);
        totalSpinner.setEnabled(enabled);
        durationSpinner.setEnabled(enabled);
        timeoutSpinner.setEnabled(enabled);
        httpVersionBox.setEnabled(enabled);
        followRedirectsBox.setEnabled(enabled);
        ignoreTlsBox.setEnabled(enabled);
        sendHostHeaderBox.setEnabled(enabled);
        headMethodBox.setEnabled(enabled);
        startBtn.setEnabled(enabled);
        stopBtn.setEnabled(!enabled);
    }

    private void msg(String m) { log(m); }
    private void log(String m) {
        SwingUtilities.invokeLater(() -> {
            if (logArea != null) {
                logArea.append(m + "\n");
                logArea.setCaretPosition(logArea.getDocument().getLength());
            }
        });
    }
    private static void logStatic(String m) { System.out.println(m); }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
            catch (Exception ignored) {}
            new LoadTesterGUI().setVisible(true);
        });
    }
}
