
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.net.URI;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public class LoadTesterGUI extends JFrame {

    private final JTextField urlField =
            new JTextField("http://127.0.0.1:8080/");

    private final JSpinner requestsSpinner =
            new JSpinner(new SpinnerNumberModel(10, 1, 100, 1));

    private final JComboBox<String> methodBox =
            new JComboBox<>(new String[]{"HEAD", "GET"});

    private final JComboBox<String> versionBox =
            new JComboBox<>(new String[]{"HTTP/1.1", "HTTP/2"});

    private final JButton startButton =
            new JButton("Start");

    private final JButton stopButton =
            new JButton("Stop");

    private final JLabel statusLabel =
            new JLabel("Status: Bereit");

    private final JLabel statisticsLabel =
            new JLabel("Gesendet: 0 | OK: 0 | Fehler: 0");

    private final JLabel latencyLabel =
            new JLabel("Durchschnittliche Antwortzeit: --");

    private final JProgressBar progressBar =
            new JProgressBar(0, 100);

    private final JTextArea logArea =
            new JTextArea();

    private final AtomicBoolean stopRequested =
            new AtomicBoolean(false);

    public LoadTesterGUI() {

        super("HTTP Performance Tester");

        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(850, 600);
        setMinimumSize(new Dimension(700, 500));
        setLocationRelativeTo(null);

        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));

        mainPanel.setBorder(
                new EmptyBorder(15, 15, 15, 15)
        );

        JPanel formPanel = new JPanel(
                new GridLayout(4, 2, 10, 10)
        );

        formPanel.add(new JLabel("Lokale Server-URL:"));
        formPanel.add(urlField);

        formPanel.add(new JLabel("Anzahl der Anfragen:"));
        formPanel.add(requestsSpinner);

        formPanel.add(new JLabel("HTTP-Methode:"));
        formPanel.add(methodBox);

        formPanel.add(new JLabel("HTTP-Version:"));
        formPanel.add(versionBox);

        JPanel buttonPanel = new JPanel(
                new FlowLayout(FlowLayout.LEFT)
        );

        buttonPanel.add(startButton);
        buttonPanel.add(stopButton);

        stopButton.setEnabled(false);

        JPanel topPanel = new JPanel(new BorderLayout());

        topPanel.add(formPanel, BorderLayout.CENTER);
        topPanel.add(buttonPanel, BorderLayout.SOUTH);

        logArea.setEditable(false);

        logArea.setFont(
                new Font(Font.MONOSPACED, Font.PLAIN, 13)
        );

        progressBar.setStringPainted(true);

        JPanel statisticsPanel = new JPanel(
                new GridLayout(4, 1, 5, 5)
        );

        statisticsPanel.add(statusLabel);
        statisticsPanel.add(statisticsLabel);
        statisticsPanel.add(latencyLabel);
        statisticsPanel.add(progressBar);

        mainPanel.add(topPanel, BorderLayout.NORTH);

        mainPanel.add(
                new JScrollPane(logArea),
                BorderLayout.CENTER
        );

        mainPanel.add(
                statisticsPanel,
                BorderLayout.SOUTH
        );

        setContentPane(mainPanel);

        startButton.addActionListener(e -> startTest());

        stopButton.addActionListener(e -> {
            stopRequested.set(true);
            stopButton.setEnabled(false);
            statusLabel.setText("Status: Wird beendet...");
        });
    }

    // Only local test environments are permitted.
    private boolean isValidLocalUrl(URI uri) {

        String scheme = uri.getScheme();
        String host = uri.getHost();

        return ("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme))
                && "127.0.0.1".equals(host)
                && uri.getUserInfo() == null
                && uri.getFragment() == null
                && uri.getPort() <= 65535
                && uri.getPort() != 0;
    }

    private void startTest() {

        final URI uri;

        try {

            uri = URI.create(urlField.getText().trim());

            if (!isValidLocalUrl(uri)) {

                throw new IllegalArgumentException(
                        "Nur lokale URLs mit 127.0.0.1 sind erlaubt."
                );
            }

        } catch (IllegalArgumentException ex) {

            JOptionPane.showMessageDialog(
                    this,
                    ex.getMessage(),
                    "Ungültige URL",
                    JOptionPane.WARNING_MESSAGE
            );

            return;
        }

        final int totalRequests =
                (Integer) requestsSpinner.getValue();

        final String method =
                (String) methodBox.getSelectedItem();

        final HttpClient.Version version =
                "HTTP/2".equals(versionBox.getSelectedItem())
                        ? HttpClient.Version.HTTP_2
                        : HttpClient.Version.HTTP_1_1;

        stopRequested.set(false);

        logArea.setText("");
        progressBar.setValue(0);

        statusLabel.setText("Status: Test läuft");

        statisticsLabel.setText(
                "Gesendet: 0 | OK: 0 | Fehler: 0"
        );

        latencyLabel.setText(
                "Durchschnittliche Antwortzeit: --"
        );

        setInputsEnabled(false);

        SwingWorker<Void, TestResult> worker =
                new SwingWorker<>() {

            @Override
            protected Void doInBackground() {

                HttpClient client = HttpClient.newBuilder()
                        .version(version)
                        .connectTimeout(Duration.ofSeconds(5))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(ProxySelector.of(null))
                        .build();

                int sent = 0;
                int success = 0;
                int failed = 0;
                int responses = 0;

                double totalLatency = 0;

                try {

                    for (int i = 1; i <= totalRequests; i++) {

                        if (stopRequested.get()) {
                            break;
                        }

                        sent++;

                        String message;

                        try {

                            HttpRequest request =
                                    HttpRequest.newBuilder(uri)
                                            .timeout(Duration.ofSeconds(5))
                                            .header(
                                                "User-Agent",
                                                "HTTP-Performance-Tester/1.0"
                                            )
                                            .method(
                                                method,
                                                HttpRequest.BodyPublishers.noBody()
                                            )
                                            .build();

                            long startTime = System.nanoTime();

                            HttpResponse<Void> response =
                                    client.send(
                                            request,
                                            HttpResponse.BodyHandlers.discarding()
                                    );

                            double latency =
                                    (System.nanoTime() - startTime)
                                            / 1_000_000.0;

                            totalLatency += latency;
                            responses++;

                            int statusCode = response.statusCode();

                            if (statusCode >= 200
                                    && statusCode < 300) {

                                success++;

                            } else {

                                failed++;
                            }

                            message = String.format(
                                    "#%03d | HTTP %d | %.2f ms | %s",
                                    i,
                                    statusCode,
                                    latency,
                                    response.version()
                            );

                        } catch (InterruptedException ex) {

                            Thread.currentThread().interrupt();
                            break;

                        } catch (Exception ex) {

                            failed++;

                            message = String.format(
                                    "#%03d | Fehler: %s",
                                    i,
                                    ex.getMessage()
                            );
                        }

                        double averageLatency =
                                responses == 0
                                        ? 0
                                        : totalLatency / responses;

                        int progress =
                                sent * 100 / totalRequests;

                        publish(new TestResult(
                                sent,
                                success,
                                failed,
                                responses,
                                averageLatency,
                                progress,
                                message
                        ));

                        // Maximum rate: two requests per second.
                        if (i < totalRequests
                                && !stopRequested.get()) {

                            try {

                                Thread.sleep(500);

                            } catch (InterruptedException ex) {

                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }

                } finally {

                    client.close();
                }

                return null;
            }

            @Override
            protected void process(List<TestResult> results) {

                for (TestResult result : results) {

                    statisticsLabel.setText(
                            "Gesendet: " + result.sent()
                                    + " | OK: " + result.success()
                                    + " | Fehler: " + result.failed()
                    );

                    if (result.responses() > 0) {

                        latencyLabel.setText(String.format(
                                "Durchschnittliche Antwortzeit: %.2f ms",
                                result.averageLatency()
                        ));
                    }

                    progressBar.setValue(result.progress());

                    logArea.append(result.message() + "\n");

                    logArea.setCaretPosition(
                            logArea.getDocument().getLength()
                    );
                }
            }

            @Override
            protected void done() {

                try {

                    get();

                    statusLabel.setText(
                            stopRequested.get()
                                    ? "Status: Abgebrochen"
                                    : "Status: Abgeschlossen"
                    );

                    logArea.append(
                            "\n--- Test beendet ---\n"
                    );

                } catch (Exception ex) {

                    statusLabel.setText("Status: Fehler");

                    logArea.append(
                            "\nFehler: " + ex.getMessage() + "\n"
                    );

                } finally {

                    setInputsEnabled(true);
                }
            }
        };

        worker.execute();
    }

    private void setInputsEnabled(boolean enabled) {

        urlField.setEnabled(enabled);
        requestsSpinner.setEnabled(enabled);
        methodBox.setEnabled(enabled);
        versionBox.setEnabled(enabled);

        startButton.setEnabled(enabled);
        stopButton.setEnabled(!enabled);
    }

    private record TestResult(
            int sent,
            int success,
            int failed,
            int responses,
            double averageLatency,
            int progress,
            String message
    ) {}

    public static void main(String[] args) {

        SwingUtilities.invokeLater(() -> {

            try {

                UIManager.setLookAndFeel(
                        UIManager.getSystemLookAndFeelClassName()
                );

            } catch (Exception ignored) {
            }

            new LoadTesterGUI().setVisible(true);
        });
    }
}
