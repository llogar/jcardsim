/*
 * Copyright 2018 Joyent, Inc
 * Copyright 2020 The University of Queensland
 * Copyright 2013 Licel LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.licel.jcardsim.remote;

import com.licel.jcardsim.base.CardManager;
import com.licel.jcardsim.base.Simulator;
import static com.licel.jcardsim.base.Simulator.ATR_SYSTEM_PROPERTY;
import static com.licel.jcardsim.base.Simulator.DEFAULT_ATR;
import com.licel.jcardsim.base.SimulatorRuntime;
import com.licel.jcardsim.utils.AIDUtil;
import com.licel.jcardsim.utils.ByteUtil;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.InvalidParameterException;
import java.util.Enumeration;
import java.util.Properties;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.net.SocketException;
import sun.misc.Signal;
import sun.misc.SignalHandler;

/**
 * VSmartCard Card Implementation.
 *
 * @author alex@cooperi.net
 */
public class VSmartCard {
    static final String DEFAULT_APPLET_AID_PROPERTY = "com.licel.jcardsim.vsmartcard.default.applet.aid";
    static final String APDU_PROTOCOL_PROPERTY = "com.licel.jcardsim.vsmartcard.protocol";
    static final String CONTACTLESS_MEDIA_DEFAULT_PROPERTY =
            "com.licel.jcardsim.vsmartcard.contactless.media.default";
    static final String RELOADER_PORT_PROPERTY = "com.licel.jcardsim.vsmartcard.reloader.port";
    static final String RELOADER_PORT_DEFAULT = "8099";
    static final String RELOADER_DELAY_PROPERTY = "com.licel.jcardsim.vsmartcard.reloader.delay";
    static final String RELOADER_DELAY_DEFAULT = "1000"; //milisec
    static final String SECONDARY_HOST_PROPERTY = "com.licel.jcardsim.vsmartcard.secondary.host";
    static final String SECONDARY_PORT_PROPERTY = "com.licel.jcardsim.vsmartcard.secondary.port";

    Simulator sim;
    ReloadThread reloader;
    static boolean logToStdout;

    public VSmartCard(String host, int port) throws IOException {
        VSmartCardTCPProtocol driverProtocol = new VSmartCardTCPProtocol();
        driverProtocol.connect(host, port);
        startThread(driverProtocol, host, port);
    }

    static public void main(String args[]) throws Exception {
        if (args.length !=1) {
            System.out.println("Usage: java com.licel.jcardsim.remote.VSmartCard <jcardsim.cfg>");
            System.exit(-1);
        }
        Properties cfg = new Properties();
        // init Simulator
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(args[0]);
            cfg.load(fis);
        } catch (Throwable t) {
            System.err.println("Unable to load configuration " + args[0] + " due to: " + t.getMessage());
            System.exit(-1);
        } finally {
            if (fis != null) {
                fis.close();
            }
        }

        System.setProperty(ATR_SYSTEM_PROPERTY, cfg.getProperty(ATR_SYSTEM_PROPERTY, DEFAULT_ATR));
        System.setProperty(RELOADER_PORT_PROPERTY, cfg.getProperty(RELOADER_PORT_PROPERTY, RELOADER_PORT_DEFAULT));
        System.setProperty(RELOADER_DELAY_PROPERTY, cfg.getProperty(RELOADER_DELAY_PROPERTY, RELOADER_DELAY_DEFAULT));

        final Enumeration<?> keys = cfg.propertyNames();
        while (keys.hasMoreElements()) {
            String propertyName = (String) keys.nextElement();
            System.setProperty(propertyName, cfg.getProperty(propertyName));
        }

        String propKey = "com.licel.jcardsim.vsmartcard.host";
        String host = System.getProperty(propKey);
        if (host == null) {
            throw new InvalidParameterException("Missing value for property: " + propKey);
        }

        propKey = "com.licel.jcardsim.vsmartcard.port";
        String port = System.getProperty(propKey);
        if (port == null) {
            throw new InvalidParameterException("Missing value for property: " + propKey);
        }

        propKey = "com.licel.jcardsim.vsmartcard.dump";
        String dump = System.getProperty(propKey);
        logToStdout = dump != null ? (Integer.parseInt(dump) & 1) == 1 : false;

        new VSmartCard(host, Integer.parseInt(port));
    }

    private void startThread(VSmartCardTCPProtocol driverProtocol, String host, int port) throws IOException {
        System.out.println("Trying to load an instance of com.licel.globalplatform.GpSimulatorRuntime");
        SimulatorRuntime simRuntime;
        try {
            simRuntime = (SimulatorRuntime)Class.forName("com.licel.globalplatform.GpSimulatorRuntime").newInstance();
            System.out.println("Succesfully loaded the instance!");
        } catch (Throwable ex) {
            ex.printStackTrace(System.err);
            System.out.println("Failed to load the instance! Will use the default SimulatorRuntime");
            simRuntime = new SimulatorRuntime();
        }
        sim = new Simulator(simRuntime);
        // Simulator defaults to T=0. Allow the VSmartCard config to expose the
        // APDU media/protocol expected by the applet (for example T=1 or T=CL).
        String protocol = System.getProperty(APDU_PROTOCOL_PROPERTY, "T=0");
        String runtimeProtocol = protocol;
        if (Boolean.parseBoolean(System.getProperty(
                CONTACTLESS_MEDIA_DEFAULT_PROPERTY, "false"))
                && protocol.toUpperCase(java.util.Locale.ENGLISH).startsWith("T=CL")) {
            // Some JCOP card OSes expose the default-media value to the applet
            // even while the host uses the contactless interface. Keep the
            // configured T=0/T=1 transport nibble but mirror that media value.
            runtimeProtocol = protocol.toUpperCase(java.util.Locale.ENGLISH).endsWith(",T1")
                    ? "T=1" : "T=0";
        }
        sim.changeProtocol(runtimeProtocol);
        int reportedProtocol = runtimeProtocol.equals("T=1") ? 0x01
                : runtimeProtocol.equals("T=0") ? 0x00 : 0x80;
        System.out.println("Configured APDU protocol " + protocol
                + "; applet APDU.getProtocol() emulated as 0x"
                + String.format("%02X", reportedProtocol));

        final IOThread ioThread = new IOThread(sim, driverProtocol, host, port);
        ShutDownHook hook = new ShutDownHook(ioThread);
        Runtime.getRuntime().addShutdownHook(hook);
        ioThread.start();
        String secondaryHost = System.getProperty(SECONDARY_HOST_PROPERTY);
        if (secondaryHost != null && !secondaryHost.trim().isEmpty()) {
            String secondaryPort = System.getProperty(SECONDARY_PORT_PROPERTY);
            if (secondaryPort == null || secondaryPort.trim().isEmpty()) {
                throw new InvalidParameterException("Secondary VPCD requires " + SECONDARY_PORT_PROPERTY);
            }
            VSmartCardTCPProtocol secondaryProtocol = new VSmartCardTCPProtocol();
            secondaryProtocol.connect(secondaryHost, Integer.parseInt(secondaryPort));
            IOThread secondaryThread = new IOThread(sim, secondaryProtocol, secondaryHost,
                    Integer.parseInt(secondaryPort), false);
            ioThread.otherReaders.add(secondaryThread);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                secondaryThread.isRunning = false;
                secondaryProtocol.disconnect();
            }));
            secondaryThread.start();
            System.out.println("Secondary VPCD connected at " + secondaryHost + ":" + secondaryPort
                    + "; sharing simulator instance");
        }
        reloader = new ReloadThread(hook);
        reloader.start();
    }

    static class ShutDownHook extends Thread {
        IOThread ioThread;

        public ShutDownHook(IOThread ioThread) {
            this.ioThread = ioThread;
        }

        public void run() {
            ioThread.isRunning = false;
            System.out.println("Shutdown connections");
            ioThread.driverProtocol.disconnect();
        }
    }

    static class ReloadThread extends Thread {
        ShutDownHook hook;

        public ReloadThread(ShutDownHook hook) {
            this.hook = hook;
        }

        @Override
        public void run() {
            try {
                String port = System.getProperty(RELOADER_PORT_PROPERTY);
                String delay = System.getProperty(RELOADER_DELAY_PROPERTY);
                try {
                    String newConfig;
                    boolean isPowerOffCmd = false;
                    do {
                        try (ServerSocket serverSocket = new ServerSocket(Integer.parseInt(port))) {
                            System.out.println("Start reloader server on port " + port);
                            try(Socket socket = serverSocket.accept()) {
                                try(BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream()))) {
                                    newConfig = reader.readLine();
                                    System.out.println("Got a new config: " + newConfig);

                                    isPowerOffCmd = "0".equalsIgnoreCase(reader.readLine());
                                    System.out.println("isPowerOffCmd: " + isPowerOffCmd);
                                }
                            }
                        }
                        if(!hook.ioThread.driverProtocol.isClosed()) {
                            Runtime.getRuntime().removeShutdownHook(hook);
                            hook.start();
                            while(!hook.ioThread.driverProtocol.isClosed()) {
                                Thread.sleep(100);
                            }
                            System.out.println("Card remove delay: " + delay + "...");
                            Thread.sleep(Integer.parseInt(delay));
                        }
                    } while(isPowerOffCmd);

                    VSmartCard.main(new String[]{ newConfig });
                } catch(InterruptedException ignore) {
                    ignore.printStackTrace(System.err);
                } catch(Exception ex) {
                    throw new RuntimeException(ex);
                }
            } catch(Throwable e) {
                e.printStackTrace(System.err);
                throw e;
            }
        }
    }

    static class IOThread extends Thread implements SignalHandler {
        VSmartCardTCPProtocol driverProtocol;
        Simulator sim;
        volatile boolean isRunning;
        final byte[] defaultAppletSelect;
        String host;
        int port;
        volatile boolean inserted;
        final java.util.List<IOThread> otherReaders = new java.util.ArrayList<>();

        public IOThread(Simulator sim, VSmartCardTCPProtocol driverProtocol, String host, int port) {
            this(sim, driverProtocol, host, port, true);
        }

        public IOThread(Simulator sim, VSmartCardTCPProtocol driverProtocol, String host, int port,
                boolean handleSignals) {
            this.sim = sim;
            this.driverProtocol = driverProtocol;
            String defaultAid = System.getProperty(DEFAULT_APPLET_AID_PROPERTY);
            this.defaultAppletSelect = defaultAid == null || defaultAid.trim().isEmpty()
                    ? null : AIDUtil.select(AIDUtil.create(defaultAid.trim()));
            isRunning = true;
            this.host = host;
            this.port = port;
            inserted = true;
            if (handleSignals) Signal.handle(new Signal("USR2"), this);
        }

       private void hexDump(String header, byte[] apdu) {
            System.out.println(header);
            for (int i = 0; i < apdu.length; i += 8) {
                System.out.printf("%04X: ", i);
                for (int j = i; j < i + 16; ++j) {
                    if (j >= apdu.length)
                        break;
                    System.out.printf("%02X %s", apdu[j], (j % 4) == 3 ? " " : "");
                }
                System.out.printf("\n");
            }
        }

        @Override
        public void run() {
            while (isRunning) {
                try {
                    if (!inserted) {
                        synchronized(this) {
                            wait();
                        }
                    }
                    int cmd = driverProtocol.readCommand();
                    switch (cmd) {
                        case VSmartCardTCPProtocol.POWER_ON:
                        case VSmartCardTCPProtocol.RESET:
                            synchronized (sim) {
                                sim.reset();
                                // Physical eOI answers GET DATA before OpenSC selects its
                                // PKCS#15 application. Select the configured default applet
                                // after reset so that this initial probe reaches the applet.
                                if (defaultAppletSelect != null) {
                                    sim.transmitCommand(defaultAppletSelect);
                                }
                            }
                            break;
                        case VSmartCardTCPProtocol.GET_ATR:
                            driverProtocol.writeData(sim.getATR());
                            break;
                        case VSmartCardTCPProtocol.APDU:
                            final byte[] apdu = driverProtocol.readData();
                            if (logToStdout)
                                hexDump("=> APDU", apdu);
                            final byte[] reply;
                            synchronized (sim) { reply = CardManager.dispatchApdu(sim, apdu); }
                            if (logToStdout)
                                hexDump("<= Reply", reply);
                            driverProtocol.writeData(reply);
                            break;
                    }
                } catch (SocketException e) {
                    if (!inserted)
                        sim.reset();
                    else
                        isRunning = false;
                } catch (Exception e) {
                    e.printStackTrace(System.err);
                } catch (Throwable e) {
                    e.printStackTrace(System.err);
                    throw e;
                }
            }
        }

        public void handle(Signal sig) {
            toggleCardPresence();
            for (IOThread reader : otherReaders) {
                reader.toggleCardPresence();
            }
        }

        private void toggleCardPresence() {
            if (inserted) {
                inserted = false;
                driverProtocol.disconnect();
                System.out.println("Smartcard removed");
            } else {
                try {
                    driverProtocol.connect(host, port);
                    inserted = true;
                    synchronized(this) {
                        notify();
                    }
                    System.out.println("Smartcard inserted");
                } catch (Exception e) {}
            }
        }
    }

}
