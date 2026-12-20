import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.net.InetAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

public class LoadTesterGUI extends JFrame {

    private static final int MAX_LOG_LINES = 500;
    private static final Set<String> ALLOWED_SCHEMES = Set.of("http", "https");
    private static final Set<String> ALLOWED_METHODS = Set.of("HEAD", "GET");

    private final JTextField urlField = new JTextField("http://127.0.0.1:8080/");
    private final JSpinner requestsSpinner = new JSpinner(new SpinnerNumberModel(50, 1, 10_000, 10));
    private final JSpinner concurrencySpinner = new JSpinner(new SpinnerNumberModel(4, 1, 64, 1));
    private final JSpinner rpsSpinner = new JSpinner(new SpinnerNumberModel(10.0, 0.5, 500.0, 1.0));
    private final JComboBox<String> methodBox = new JComboBox<>(new String[]{"HEAD", "GET"});
    private final JComboBox<String> versionBox = new JComboBox<>(new String[]{"HTTP/1.1", "HTTP/2"});

    private final JButton startButton = new JButton("Start");
    private final JButton stopButton = new JButton("Stop");

    private final JLabel statusLabel = new JLabel("Status: Bereit");
    private final JLabel statisticsLabel = new JLabel("Gesendet: 0 | OK: 0 | Fehler: 0 | RPS: 0.0");
    private final JLabel latencyLabel = new JLabel("Latenz (avg / p50 / p95 / p99): --");
    private final JProgressBar progressBar = new JProgressBar(0, 100);
    private final JTextArea logArea = new JTextArea();

    private volatile AtomicBoolean currentCancelFlag;

    public LoadTesterGUI() {
        super("HTTP Performance Tester (v2 - Single Class)");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(920, 650);
        setMinimumSize(new Dimension(760, 520));
        setLocationRelativeTo(null);

        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));
        mainPanel.setBorder(new EmptyBorder(15, 15, 15, 15));

        JPanel formPanel = new JPanel(new GridLayout(3, 4, 10, 10));
        formPanel.add(new JLabel("Lokale Server-URL:"));
        formPanel.add(urlField);
        formPanel.add(new JLabel("Anzahl Anfragen:"));
        formPanel.add(requestsSpinner);

        formPanel.add(new JLabel("Parallelität (Threads):"));
        formPanel.add(concurrencySpinner);
        formPanel.add(new JLabel("Max. RPS:"));
        formPanel.add(rpsSpinner);

        formPanel.add(new JLabel("HTTP-Methode:"));
        formPanel.add(methodBox);
        formPanel.add(new JLabel("HTTP-Version:"));
        formPanel.add(versionBox);

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttonPanel.add(startButton);
        buttonPanel.add(stopButton);
        stopButton.setEnabled(false);

        JPanel topPanel = new JPanel(new BorderLayout());
        topPanel.add(formPanel, BorderLayout.CENTER);
        topPanel.add(buttonPanel, BorderLayout.SOUTH);

        logArea.setEditable(false);
        logArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        progressBar.setStringPainted(true);

        JPanel statsPanel = new JPanel(new GridLayout(4, 1, 5, 5));
        statsPanel.add(statusLabel);
        statsPanel.add(statisticsLabel);
        statsPanel.add(latencyLabel);
        statsPanel.add(progressBar);

        mainPanel.add(topPanel, BorderLayout.NORTH);
        mainPanel.add(new JScrollPane(logArea), BorderLayout.CENTER);
        mainPanel.add(statsPanel, BorderLayout.SOUTH);
        setContentPane(mainPanel);

        startButton.addActionListener(e -> startTest());
        stopButton.addActionListener(e -> stopTest());
    }

    private void stopTest() {
        AtomicBoolean flag = currentCancelFlag;
        if (flag != null) {
            flag.set(true);
        }
        stopButton.setEnabled(false);
        statusLabel.setText("Status: Wird beendet...");
    }

    private void startTest() {
        final String method = (String) methodBox.getSelectedItem();
        final URI uri;
        try {
            uri = URI.create(urlField.getText().trim());
            validateLocalTarget(uri, method);
        } catch (IllegalArgumentException ex) {
            JOptionPane.showMessageDialog(this, ex.getMessage(), "Ungültige Konfiguration", JOptionPane.WARNING_MESSAGE);
            return;
        }

        final int totalRequests = (Integer) requestsSpinner.getValue();
        final int concurrency = (Integer) concurrencySpinner.getValue();
        final double maxRps = (Double) rpsSpinner.getValue();
        final HttpClient.Version version = "HTTP/2".equals(versionBox.getSelectedItem())
                ? HttpClient.Version.HTTP_2
                : HttpClient.Version.HTTP_1_1;

        LoadTestConfig config = new LoadTestConfig(
                uri, method, version, totalRequests, concurrency, maxRps,
                Duration.ofSeconds(5), Duration.ofSeconds(5)
        );

        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        currentCancelFlag = cancelFlag;
        AtomicInteger completed = new AtomicInteger(0);
        AtomicInteger okCount = new AtomicInteger(0);
        AtomicInteger errCount = new AtomicInteger(0);

        logArea.setText("");
        progressBar.setValue(0);
        statusLabel.setText("Status: Test läuft");
        setInputsEnabled(false);

        SwingWorker<TestSummary, String> worker = new SwingWorker<>() {
            @Override
            protected TestSummary doInBackground() {
                try (LoadEngine engine = new LoadEngine(concurrency)) {
                    return engine.run(config, cancelFlag, sample -> {
                        int done = completed.incrementAndGet();
                        if (sample.isSuccess()) okCount.incrementAndGet();
                        else errCount.incrementAndGet();

                        String line = sample.error() == null
                                ? String.format("#%04d | HTTP %d | %.2f ms | %s",
                                sample.sequence(), sample.statusCode(), sample.latencyMs(), sample.version())
                                : String.format("#%04d | ERR | %s", sample.sequence(), sample.error());

                        publish(line);
                        int pct = Math.min(100, done * 100 / totalRequests);
                        SwingUtilities.invokeLater(() -> {
                            progressBar.setValue(pct);
                            statisticsLabel.setText(String.format(
                                    "Gesendet: %d | OK: %d | Fehler: %d",
                                    done, okCount.get(), errCount.get()
                            ));
                        });
                    });
                }
            }

            @Override
            protected void process(List<String> chunks) {
                for (String line : chunks) {
                    appendBoundedLog(line);
                }
            }

            @Override
            protected void done() {
                try {
                    TestSummary summary = get();
                    statusLabel.setText(summary.cancelled() ? "Status: Abgebrochen" : "Status: Abgeschlossen");
                    statisticsLabel.setText(String.format(
                            "Gesendet: %d | OK: %d | Fehler: %d | RPS: %.2f | Statuses: %s",
                            summary.sent(), summary.success(), summary.failed(),
                            summary.throughputRps(), summary.statusCounts()
                    ));
                    latencyLabel.setText(String.format(
                            "Latenz (avg / p50 / p95 / p99): %.2f / %.2f / %.2f / %.2f ms",
                            summary.avgLatencyMs(), summary.p50LatencyMs(),
                            summary.p95LatencyMs(), summary.p99LatencyMs()
                    ));
                } catch (Exception ex) {
                    statusLabel.setText("Status: Fehler");
                    appendBoundedLog("Fatal: " + ex.getMessage());
                } finally {
                    setInputsEnabled(true);
                }
            }
        };

        worker.execute();
    }

    private static void validateLocalTarget(URI uri, String method) {
        if (uri == null || uri.getScheme() == null || uri.getHost() == null) {
            throw new IllegalArgumentException("Invalid URI.");
        }
        if (!ALLOWED_SCHEMES.contains(uri.getScheme().toLowerCase())) {
            throw new IllegalArgumentException("Only HTTP/HTTPS schemes are allowed.");
        }
        if (!ALLOWED_METHODS.contains(method)) {
            throw new IllegalArgumentException("Unsupported HTTP method: " + method);
        }
        if (uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("UserInfo and fragments are not permitted.");
        }

        int effectivePort = uri.getPort() == -1
                ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80)
                : uri.getPort();
        if (effectivePort < 1 || effectivePort > 65535) {
            throw new IllegalArgumentException("Port out of range.");
        }
        if (!"127.0.0.1".equals(uri.getHost())) {
            throw new IllegalArgumentException("Only 127.0.0.1 loopback targets are permitted.");
        }

        try {
            InetAddress resolved = InetAddress.getByName(uri.getHost());
            if (!resolved.isLoopbackAddress()) {
                throw new IllegalArgumentException("Resolved address is not loopback.");
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Cannot resolve target host.", e);
        }
    }

    private void appendBoundedLog(String line) {
        logArea.append(line + "\n");
        if (logArea.getLineCount() > MAX_LOG_LINES) {
            try {
                int endOffset = logArea.getLineEndOffset(logArea.getLineCount() - MAX_LOG_LINES - 1);
                logArea.replaceRange("", 0, endOffset);
            } catch (Exception ignored) {
            }
        }
        logArea.setCaretPosition(logArea.getDocument().getLength());
    }

    private void setInputsEnabled(boolean enabled) {
        urlField.setEnabled(enabled);
        requestsSpinner.setEnabled(enabled);
        concurrencySpinner.setEnabled(enabled);
        rpsSpinner.setEnabled(enabled);
        methodBox.setEnabled(enabled);
        versionBox.setEnabled(enabled);
        startButton.setEnabled(enabled);
        stopButton.setEnabled(!enabled);
    }

    private record LoadTestConfig(
            URI targetUri,
            String method,
            HttpClient.Version version,
            int totalRequests,
            int concurrency,
            double maxRequestsPerSecond,
            Duration requestTimeout,
            Duration connectTimeout
    ) {}

    private record RequestSample(
            long sequence,
            int statusCode,
            double latencyMs,
            HttpClient.Version version,
            String error
    ) {
        boolean isSuccess() {
            return error == null && statusCode >= 200 && statusCode < 400;
        }
    }

    private record TestSummary(
            long sent,
            long success,
            long failed,
            double throughputRps,
            double avgLatencyMs,
            double p50LatencyMs,
            double p95LatencyMs,
            double p99LatencyMs,
            Map<Integer, Long> statusCounts,
            boolean cancelled
    ) {}

    private static final class MetricsAggregator {
        private final LongAdder sent = new LongAdder();
        private final LongAdder success = new LongAdder();
        private final LongAdder failed = new LongAdder();
        private final ConcurrentHashMap<Integer, LongAdder> statusCounts = new ConcurrentHashMap<>();
        private final List<Double> latenciesMs = Collections.synchronizedList(new ArrayList<>());
        private final long startNanos = System.nanoTime();

        void record(RequestSample sample) {
            sent.increment();
            if (sample.isSuccess()) success.increment();
            else failed.increment();

            if (sample.error() == null) {
                statusCounts.computeIfAbsent(sample.statusCode(), k -> new LongAdder()).increment();
                latenciesMs.add(sample.latencyMs());
            }
        }

        TestSummary snapshot(boolean cancelled) {
            long totalSent = sent.sum();
            long totalSuccess = success.sum();
            long totalFailed = failed.sum();

            double elapsedSec = Math.max((System.nanoTime() - startNanos) / 1_000_000_000.0, 0.000_001);
            double rps = totalSent / elapsedSec;

            List<Double> sorted;
            synchronized (latenciesMs) {
                sorted = new ArrayList<>(latenciesMs);
            }
            sorted.sort(Comparator.naturalOrder());

            double avg = sorted.isEmpty() ? 0.0
                    : sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);

            Map<Integer, Long> statuses = new TreeMap<>();
            statusCounts.forEach((code, adder) -> statuses.put(code, adder.sum()));

            return new TestSummary(
                    totalSent, totalSuccess, totalFailed, rps, avg,
                    percentile(sorted, 0.50),
                    percentile(sorted, 0.95),
                    percentile(sorted, 0.99),
                    statuses, cancelled
            );
        }

        private static double percentile(List<Double> sorted, double q) {
            if (sorted.isEmpty()) return 0.0;
            int index = (int) Math.ceil(q * sorted.size()) - 1;
            return sorted.get(Math.max(0, Math.min(index, sorted.size() - 1)));
        }
    }

    private static final class LoadEngine implements AutoCloseable {
        private final ExecutorService executor;

        LoadEngine(int concurrency) {
            this.executor = Executors.newFixedThreadPool(concurrency);
        }

        TestSummary run(LoadTestConfig config, AtomicBoolean cancelled, Consumer<RequestSample> onSample) {
            validateLocalTarget(config.targetUri(), config.method());
            MetricsAggregator metrics = new MetricsAggregator();
            long intervalNanos = (long) (1_000_000_000.0 / config.maxRequestsPerSecond());

            try (HttpClient client = HttpClient.newBuilder()
                    .version(config.version())
                    .connectTimeout(config.connectTimeout())
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(ProxySelector.of(null))
                    .executor(executor)
                    .build()) {

                List<Future<Void>> futures = new ArrayList<>(config.totalRequests());
                long nextAllowedStart = System.nanoTime();

                for (long seq = 1; seq <= config.totalRequests(); seq++) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                        break;
                    }

                    long now = System.nanoTime();
                    if (now < nextAllowedStart) {
                        long sleepMillis = (nextAllowedStart - now) / 1_000_000L;
                        long sleepNanos = (nextAllowedStart - now) % 1_000_000L;
                        Thread.sleep(sleepMillis, (int) sleepNanos);
                    }
                    nextAllowedStart = Math.max(System.nanoTime(), nextAllowedStart) + intervalNanos;

                    final long requestSeq = seq;
                    Callable<Void> task = () -> {
                        if (cancelled.get()) return null;

                        HttpRequest request = HttpRequest.newBuilder(config.targetUri())
                                .timeout(config.requestTimeout())
                                .header("User-Agent", "HTTP-Performance-Tester/2.0")
                                .method(config.method(), HttpRequest.BodyPublishers.noBody())
                                .build();

                        long start = System.nanoTime();
                        try {
                            HttpResponse<Void> response = client.send(
                                    request,
                                    HttpResponse.BodyHandlers.discarding()
                            );
                            double latencyMs = (System.nanoTime() - start) / 1_000_000.0;
                            RequestSample sample = new RequestSample(
                                    requestSeq, response.statusCode(), latencyMs, response.version(), null
                            );
                            metrics.record(sample);
                            onSample.accept(sample);
                        } catch (Exception ex) {
                            double latencyMs = (System.nanoTime() - start) / 1_000_000.0;
                            RequestSample sample = new RequestSample(
                                    requestSeq, 0, latencyMs, config.version(),
                                    ex.getClass().getSimpleName() + ": " + ex.getMessage()
                            );
                            metrics.record(sample);
                            onSample.accept(sample);
                        }
                        return null;
                    };

                    futures.add(executor.submit(task));
                }

                for (Future<Void> f : futures) {
                    if (cancelled.get()) {
                        f.cancel(true);
                        continue;
                    }
                    try {
                        f.get();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        cancelled.set(true);
                        break;
                    } catch (ExecutionException ignored) {
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelled.set(true);
            }

            return metrics.snapshot(cancelled.get());
        }

        @Override
        public void close() {
            executor.shutdownNow();
            try {
                executor.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
            }
            new LoadTesterGUI().setVisible(true);
        });
    }
}

