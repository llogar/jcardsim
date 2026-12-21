// SPDX-FileCopyrightText: 2025 Martin Paljak <martin@martinpaljak.net>
// SPDX-License-Identifier: Apache-2.0
package pro.javacard.engine.tool;

import apdu4j.core.BIBO;
import apdu4j.core.BIBOException;
import apdu4j.core.BIBOSA;
import apdu4j.core.CardInfo;
import apdu4j.remote.AbstractTCPAdapter;
import apdu4j.remote.JCSDKClient;
import apdu4j.remote.JCSDKServer;
import apdu4j.remote.VSmartCardClient;
import apdu4j.prefs.PreferenceProvider;
import apdu4j.prefs.Preferences;
import com.licel.jcardsim.base.InstallSpec;
import com.licel.jcardsim.base.TransientMemory;
import javacard.framework.Applet;
import javacard.framework.SystemException;
import joptsimple.OptionException;
import joptsimple.OptionParser;
import joptsimple.OptionSet;
import joptsimple.OptionSpec;
import org.bouncycastle.util.encoders.Hex;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.utils.NonBlockingReader;
import pro.javacard.capfile.CAPFile;
import pro.javacard.engine.JavaCardEngine;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public class JCardTool {
    static OptionParser parser = new OptionParser();

    // Generic options
    static OptionSpec<Void> OPT_HELP = parser.acceptsAll(Arrays.asList("h", "help"), "Show this help").forHelp();
    static OptionSpec<Void> OPT_VERSION = parser.acceptsAll(Arrays.asList("V", "version"), "Show version");
    static OptionSpec<Void> OPT_CONTROL = parser.acceptsAll(Arrays.asList("c", "control"), "Start control interface");

    // VSmartCard options
    static OptionSpec<Void> OPT_VSMARTCARD = parser.accepts("vsmartcard", "Run a VSmartCard client");
    static OptionSpec<Integer> OPT_VSMARTCARD_PORT = parser.accepts("vsmartcard-port", "VSmartCard port").withRequiredArg().ofType(Integer.class).defaultsTo(VSmartCardClient.DEFAULT_VSMARTCARD_PORT);
    static OptionSpec<String> OPT_VSMARTCARD_HOST = parser.accepts("vsmartcard-host", "VSmartCard host").withRequiredArg().ofType(String.class).defaultsTo(VSmartCardClient.DEFAULT_VSMARTCARD_HOST);
    static OptionSpec<String> OPT_VSMARTCARD_ATR = parser.accepts("vsmartcard-atr", "VSmartCard ATR").withRequiredArg().ofType(String.class);
    static OptionSpec<String> OPT_VSMARTCARD_PROTOCOL = parser.accepts("vsmartcard-protocol", "VSmartCard protocol").withRequiredArg().ofType(String.class).defaultsTo("*");
    // A second VSmartCard reader for the same card, for example the Windows VPCD reader
    static OptionSpec<String> OPT_VSMARTCARD_SECONDARY_HOST = parser.accepts("vsmartcard-secondary-host", "Secondary VSmartCard host (default: 127.0.0.1)").withRequiredArg().ofType(String.class);
    static OptionSpec<Integer> OPT_VSMARTCARD_SECONDARY_PORT = parser.accepts("vsmartcard-secondary-port", "Secondary VSmartCard port (default: " + VSmartCardClient.DEFAULT_VSMARTCARD_PORT + ")").withRequiredArg().ofType(Integer.class);
    // The secondary reader connects only when asked to, so it does not see the card being set up
    static OptionSpec<Void> OPT_CONNECT_SECONDARY = parser.accepts("connect-secondary", "Connect the secondary VSmartCard reader of a running JCardEngine");
    static OptionSpec<Integer> OPT_CONTROL_PORT = parser.accepts("control-port", "Local control port for --connect-secondary").withRequiredArg().ofType(Integer.class).defaultsTo(35990);

    // Oracle options
    static OptionSpec<Void> OPT_JCSDK = parser.accepts("jcsdk", "Run a JCSDK server");
    static OptionSpec<Integer> OPT_JCSDK_PORT = parser.accepts("jcsdk-port", "JCSDK port").withRequiredArg().ofType(Integer.class).defaultsTo(JCSDKServer.DEFAULT_JCSDK_PORT);
    static OptionSpec<String> OPT_JCSDK_HOST = parser.accepts("jcsdk-host", "JCSDK host").withRequiredArg().ofType(String.class).defaultsTo(JCSDKServer.DEFAULT_JCSDK_HOST);
    static OptionSpec<String> OPT_JCSDK_ATR = parser.accepts("jcsdk-atr", "JCSDK ATR").withRequiredArg().ofType(String.class);
    static OptionSpec<String> OPT_JCSDK_PROTOCOL = parser.accepts("jcsdk-protocol", "JCSDK protocol").withRequiredArg().ofType(String.class).defaultsTo("*");

    // Passthrough
    static OptionSpec<String> OPT_PASSTHROUGH_HOST = parser.accepts("passthrough-host", "JCSDK simulator host").withRequiredArg().ofType(String.class);
    static OptionSpec<Integer> OPT_PASSTHROUGH_PORT = parser.accepts("passthrough-port", "JCSDK simulator port").withRequiredArg().ofType(Integer.class).defaultsTo(JCSDKServer.DEFAULT_JCSDK_PORT);

    // .cap/.jar files to load
    static OptionSpec<File> toLoad = parser.nonOptions("path to .cap or .jar or classes directory").ofType(File.class);

    static OptionSpec<String> OPT_APPLET = parser.accepts("applet", "Applet class to install").withRequiredArg().ofType(String.class);
    static OptionSpec<String> OPT_PARAMS = parser.accepts("params", "Installation parameters").withRequiredArg().ofType(String.class);
    static OptionSpec<String> OPT_AID = parser.accepts("aid", "Applet AID").withRequiredArg().ofType(String.class);
    static OptionSpec<Integer> OPT_MEMORY_SIZE = parser.accepts("memory-size", "Memory size in bytes for each of transient reset, transient deselect and persistent memory (default: " + TransientMemory.DEFAULT_MEMORY_SIZE + ")").withRequiredArg().ofType(Integer.class);

    // Class loader for .jar/.cap/classes
    static final AppletClassLoader loader = new AppletClassLoader();


    // An adapter announces the card by what its session says, so an ATR asked for on the command
    // line is published on the sessions handed to the adapter. Without one, the adapter picks a
    // default the protocol in use can be negotiated from.
    static Function<String, BIBO> withATR(Function<String, BIBO> sim, OptionSet options, OptionSpec<String> spec) {
        if (!options.has(spec)) {
            return sim;
        }
        byte[] atr = Hex.decode(options.valueOf(spec));
        return protocol -> new BIBOSA(sim.apply(protocol), CardInfo.params(atr, protocol));
    }

    // A card shared by several readers. An adapter holds its session from power up to power down,
    // and a session holds the simulator lock, so one reader would lock the other out. Here the lock
    // is held only for one APDU instead. A power up from any reader resets the card, which then
    // selects its default applet on the next APDU.
    static Function<String, BIBO> shared(JavaCardEngine sim) {
        return protocol -> {
            sim.connect(protocol, true).close(); // reset
            return new BIBO() {
                private volatile boolean closed;

                @Override
                public byte[] transceive(byte[] command) throws BIBOException {
                    if (closed) {
                        throw new BIBOException("session closed");
                    }
                    try (BIBO session = sim.connect(protocol)) {
                        return session.transceive(command);
                    }
                }

                @Override
                public void close() {
                    closed = true;
                }
            };
        };
    }

    static AbstractTCPAdapter vsmartcard(Function<String, BIBO> card, OptionSet options, String host, int port) {
        AbstractTCPAdapter adapter = new VSmartCardClient(withATR(card, options, OPT_VSMARTCARD_ATR));
        adapter = adapter.withProtocol(options.valueOf(OPT_VSMARTCARD_PROTOCOL));
        adapter = adapter.withHost(host);
        adapter = adapter.withPort(port);
        return adapter;
    }

    public static void main(String[] args) {
        String version = JCardTool.class.getPackage().getImplementationVersion();

        try {
            OptionSet options = parser.parse(args);

            if (options.has(OPT_VERSION)) {
                System.out.println("JCardEngine v" + version);
                return;
            }

            if (options.has(OPT_HELP) || args.length == 0) {
                parser.printHelpOn(System.out);
                return;
            }

            if (options.has(OPT_CONNECT_SECONDARY)) {
                System.exit(connectSecondary(options.valueOf(OPT_CONTROL_PORT)) ? 0 : 1);
            }

            if (options.nonOptionArguments().isEmpty() && !options.has(OPT_PASSTHROUGH_HOST)) {
                System.err.println("Missing applets. Check --help");
                System.exit(2);
            }


            ExecutorService exec = Executors.newFixedThreadPool(3);
            // Written to by the control thread when the secondary reader connects
            List<AbstractTCPAdapter> adapters = new CopyOnWriteArrayList<>();

            if (options.has(OPT_PASSTHROUGH_HOST)) {
                JCSDKClient upstream = new JCSDKClient(options.valueOf(OPT_PASSTHROUGH_HOST), options.valueOf(OPT_PASSTHROUGH_PORT));
                AbstractTCPAdapter adapter = new VSmartCardClient(withATR(upstream, options, OPT_VSMARTCARD_ATR));
                adapter = adapter.withHost(options.valueOf(OPT_VSMARTCARD_HOST));
                adapter = adapter.withPort(options.valueOf(OPT_VSMARTCARD_PORT));
                adapters.add(adapter);
            } else {
                Set<String> availableApplets = new TreeSet<>();
                Map<String, byte[]> defaultAID = new HashMap<>();

                // Set up simulator. Right now a sample thingy
                // Preferences from system properties (-Djcardengine.*), with command line options on top
                Preferences preferences = Preferences.from(PreferenceProvider.systemProperties());
                if (options.has(OPT_MEMORY_SIZE)) {
                    preferences = preferences.with(JavaCardEngine.MEMORY_SIZE, options.valueOf(OPT_MEMORY_SIZE));
                }
                JavaCardEngine sim = new JavaCardEngine.Builder().withClassLoader(loader).preferences(preferences).build();

                // Load non-options as applets & classes
                for (File f : options.valuesOf(toLoad)) {
                    Path p = f.toPath();
                    Path filename = p.getFileName();
                    if (filename == null) {
                        throw new FileNotFoundException("Not a file: " + p);
                    }

                    if (Files.isRegularFile(p) && filename.toString().endsWith(".cap")) {
                        CAPFile cap = CAPFile.fromFile(p);
                        for (Map.Entry<pro.javacard.capfile.AID, String> app : cap.getApplets().entrySet()) {
                            defaultAID.put(app.getValue(), app.getKey().getBytes());
                        }
                    }
                    availableApplets.addAll(loader.addApplet(p));
                }

                List<InstallSpec> spec = new ArrayList<>();

                if (availableApplets.isEmpty()) {
                    System.err.println("No applets found");
                    System.exit(1);
                } else if (options.has(OPT_APPLET)) {
                    Class<? extends Applet> applet = requireExtendsApplet(loader.loadClass(options.valueOf(OPT_APPLET)));
                    final byte[] aid;
                    if (!options.has(OPT_AID) && defaultAID.containsKey(options.valueOf(OPT_APPLET))) {
                        aid = defaultAID.get(options.valueOf(OPT_APPLET));
                    } else {
                        aid = Hex.decode(options.valueOf(OPT_AID));
                    }
                    byte[] params = options.has(OPT_PARAMS) ? Hex.decode(options.valueOf(OPT_PARAMS)) : null;
                    spec.add(InstallSpec.of(aid, applet, params));
                } else if (availableApplets.size() == 1) {
                    String klass = availableApplets.iterator().next();
                    Class<? extends Applet> applet = requireExtendsApplet(loader.loadClass(klass));
                    final byte[] aid;
                    if (!options.has(OPT_AID) && defaultAID.containsKey(klass)) {
                        aid = defaultAID.get(klass);
                    } else {
                        aid = Hex.decode(options.valueOf(OPT_AID));
                    }
                    byte[] params = options.has(OPT_PARAMS) ? Hex.decode(options.valueOf(OPT_PARAMS)) : null;
                    spec.add(InstallSpec.of(aid, applet, params));
                } else {
                    System.err.println("Multiple applets found, use --applet");
                    for (String applet : availableApplets) {
                        System.err.println("- " + applet);
                    }
                    System.exit(1);
                }

                for (InstallSpec s : spec) {
                    sim.installApplet(s.getAID(), s.getAppletClass(), s.getParamters());
                }

                boolean secondary = options.has(OPT_VSMARTCARD_SECONDARY_HOST) || options.has(OPT_VSMARTCARD_SECONDARY_PORT);
                if (secondary || options.has(OPT_VSMARTCARD) || options.has(OPT_VSMARTCARD_PORT) || options.has(OPT_VSMARTCARD_HOST) || options.has(OPT_VSMARTCARD_PROTOCOL) || options.has(OPT_VSMARTCARD_ATR)) {
                    // With two readers, both share the card per APDU; one reader keeps its session.
                    Function<String, BIBO> card = secondary ? shared(sim) : p -> sim.connectFor(Duration.ofSeconds(1), p, true); // TODO: parameter for timeout
                    adapters.add(vsmartcard(card, options, options.valueOf(OPT_VSMARTCARD_HOST), options.valueOf(OPT_VSMARTCARD_PORT)));
                    if (secondary) {
                        String host = options.has(OPT_VSMARTCARD_SECONDARY_HOST) ? options.valueOf(OPT_VSMARTCARD_SECONDARY_HOST) : VSmartCardClient.DEFAULT_VSMARTCARD_HOST;
                        int port = options.has(OPT_VSMARTCARD_SECONDARY_PORT) ? options.valueOf(OPT_VSMARTCARD_SECONDARY_PORT) : VSmartCardClient.DEFAULT_VSMARTCARD_PORT;
                        // Not started here: "jcard.jar --connect-secondary" starts it
                        AbstractTCPAdapter adapter = vsmartcard(card, options, host, port);
                        String where = host + ":" + port;
                        int controlPort = options.valueOf(OPT_CONTROL_PORT);
                        serveControl(controlPort, () -> {
                            adapters.add(adapter);
                            exec.submit(adapter);
                            System.err.println("Secondary VSmartCard reader connected at " + where + "; sharing the card");
                        }, where);
                        System.err.println("Secondary VSmartCard reader at " + where + " waits for: jcard.jar --connect-secondary --control-port " + controlPort);
                    }
                }

                if (options.has(OPT_JCSDK) || options.has(OPT_JCSDK_PORT) || options.has(OPT_JCSDK_HOST) || options.has(OPT_JCSDK_PROTOCOL) || options.has(OPT_JCSDK_ATR)) {
                    AbstractTCPAdapter adapter = new JCSDKServer(withATR(sim::connect, options, OPT_JCSDK_ATR));
                    adapter = adapter.withProtocol(options.valueOf(OPT_JCSDK_PROTOCOL));
                    adapter = adapter.withHost(options.valueOf(OPT_JCSDK_HOST));
                    adapter = adapter.withPort(options.valueOf(OPT_JCSDK_PORT));
                    adapters.add(adapter);
                }
            }

            // Trap ctrl-c and similar signals
            Thread shutdownThread = new Thread(() -> {
                System.err.println("Ctrl-C, quitting JCardEngine");
                exec.shutdownNow();
            });

            if (adapters.isEmpty()) {
                System.err.println("Use one of --vsmartcard or --jcsdk or --passthrough-host");
                System.exit(2);
            }

            Runtime.getRuntime().addShutdownHook(shutdownThread);
            if (options.has(OPT_CONTROL)) {
                adapters.forEach(exec::submit);
                boolean connected = true;
                // nativeSignals seems to be the trick to keep ctrl-c working with raw mode
                TerminalBuilder tb = TerminalBuilder.builder().nativeSignals(false).system(true).graphemeCluster(false);
                try (Terminal terminal = tb.build()) {
                    terminal.enterRawMode();
                    NonBlockingReader reader = terminal.reader();
                    while (!Thread.currentThread().isInterrupted()) {
                        int c = reader.read();
                        if (c == 27 || c == 113) {
                            // esc or q
                            System.err.println("Quit.");
                            break;
                        } else if (c == 116) {
                            // 't' tap/reset
                            System.err.println("Triggering a fresh tap: boop!");
                            adapters.forEach(AbstractTCPAdapter::tap);
                        } else if (c == 99) {
                            // 'c' for connection state
                            connected = !connected;
                            boolean finalConnected = connected;
                            System.err.println(String.format("%s the card", connected ? "Connecting" : "Disconnecting"));
                            adapters.forEach(a -> a.connected(finalConnected));
                        } else {
                            // print help
                            //System.err.println("Unknown key: " + c);
                            System.err.println("Press 't' to trigger tap, 'c' to toggle connection, 'q' or Esc to quit.");
                        }
                    }
                }
            } else {
                // This blocks until all are done, unless ctrl-c is hit
                exec.invokeAll(adapters);
            }

            Runtime.getRuntime().removeShutdownHook(shutdownThread);
            exec.shutdownNow();
            while (!exec.isTerminated()) {
                if (exec.awaitTermination(1, TimeUnit.MINUTES)) {
                    break;
                }
            }
            System.err.println("Thank you for using JCardEngine v" + version + "!");
        } catch (OptionException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println(e.getClass().getSimpleName() + ": " + e.getMessage());
            System.exit(2);
        }
    }

    // The running side of --connect-secondary: a one-line command on a loopback port.
    static void serveControl(int port, Runnable connect, String where) throws IOException {
        ServerSocket server = new ServerSocket(port, 5, InetAddress.getLoopbackAddress());
        Thread thread = new Thread(() -> {
            boolean connected = false;
            while (!server.isClosed()) {
                try (Socket client = server.accept()) {
                    client.setSoTimeout(5000);
                    var in = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                    var out = new PrintWriter(new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8), true);
                    String command = in.readLine();
                    if (!"connect-secondary".equals(command)) {
                        out.println("ERROR unknown command: " + command);
                    } else if (connected) {
                        out.println("OK secondary reader already connected at " + where);
                    } else {
                        connect.run();
                        connected = true;
                        out.println("OK secondary reader connected at " + where);
                    }
                } catch (IOException e) {
                    System.err.println("Control port: " + e.getMessage());
                }
            }
        }, "Control");
        thread.setDaemon(true);
        thread.start();
    }

    // The client side of --connect-secondary.
    static boolean connectSecondary(int port) {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(5000);
            var out = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8), true);
            var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out.println("connect-secondary");
            String reply = in.readLine();
            System.out.println(reply);
            return reply != null && reply.startsWith("OK");
        } catch (IOException e) {
            System.err.println("No JCardEngine with a secondary reader on control port " + port + ": " + e.getMessage());
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Class<? extends Applet> requireExtendsApplet(Class<?> cls) {
        System.out.println("Validating " + cls.getName());
        if (!Applet.class.isAssignableFrom(cls)) {
            throw new SystemException(SystemException.ILLEGAL_VALUE);
        }
        return (Class<? extends Applet>) cls;
    }
}
