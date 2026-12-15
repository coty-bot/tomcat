/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.tomcat.integration.distribution;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.Assert;
import org.junit.Assume;

import org.apache.catalina.startup.LoggingBaseTest;
import org.apache.tomcat.util.compat.JrePlatform;

/**
 * Drives the scripts in the bin directory of the Tomcat distribution built by the deploy target (output/build by
 * default) against a private CATALINA_BASE. The distribution itself is used as CATALINA_HOME and is never modified.
 * <p>
 * The private CATALINA_BASE contains a copy of the distribution's conf directory and ROOT web application (all the
 * web applications after {@link #deployAllWebapps()}). The only change made to the configuration is that the ports of
 * the shutdown listener and the HTTP connector in server.xml are replaced with system property references so each test
 * can use free ports. By default the properties are passed to Tomcat with JAVA_OPTS, which catalina.sh and catalina.bat
 * use both to start and to stop Tomcat.
 * <p>
 * Every process started is stopped by {@link #cleanUp()}, first by sending the shutdown command to the shutdown port
 * (which also stops a Tomcat that was started in the background or by cmd.exe) and then by killing it. Every JVM
 * started with the options from {@link #getJavaOptions()} is tagged with a unique ID so, on Windows, a JVM that does
 * not stop can be found and killed even though Java 8 cannot list the processes cmd.exe started.
 * <p>
 * This class, and the tests that use it, only use Java 8 APIs so they are the same in every branch of Tomcat that is
 * supported. Features the distribution or the JRE do not have are detected and the tests that need them are skipped.
 */
public class TesterDistribution {

    public static final boolean WINDOWS = JrePlatform.IS_WINDOWS;
    public static final String SCRIPT_EXTENSION = WINDOWS ? ".bat" : ".sh";

    public static final String HTTP_PORT_PROPERTY = "tomcat.test.http.port";
    public static final String SHUTDOWN_PORT_PROPERTY = "tomcat.test.shutdown.port";
    public static final String ID_PROPERTY = "tomcat.test.distribution.id";

    /*
     * The value of the shutdown attribute in the server.xml of the distribution.
     */
    private static final String SHUTDOWN_COMMAND = "SHUTDOWN";

    /*
     * JEP 486 permanently disabled the SecurityManager from Java 24.
     */
    private static final int LAST_JAVA_VERSION_WITH_SECURITY_MANAGER = 23;

    /*
     * Starting Tomcat with a SecurityManager on a slow CI system may take a while.
     */
    public static final long TIMEOUT_SECONDS = Boolean.getBoolean("tomcat.test.relaxTiming") ? 180 : 60;

    /*
     * Environment variables that are read by the scripts or by the JVM. They are removed from the environment inherited
     * from the build so the test controls the configuration the scripts see.
     */
    private static final List<String> SCRIPT_ENVIRONMENT = Arrays.asList("CATALINA_BASE", "CATALINA_HOME",
            "CATALINA_LOGGING_CONFIG", "CATALINA_OPTS", "CATALINA_OUT", "CATALINA_OUT_CMD", "CATALINA_PID",
            "CATALINA_TMPDIR", "CLASSPATH", "JAVA_ENDORSED_DIRS", "JAVA_HOME", "JAVA_OPTS", "JAVA_TOOL_OPTIONS",
            "JDK_JAVA_OPTIONS", "JPDA_ADDRESS", "JPDA_OPTS", "JPDA_SUSPEND", "JPDA_TRANSPORT", "JRE_HOME",
            "JSSE_OPTS", "JSVC_OPTS", "LOGGING_CONFIG", "LOGGING_MANAGER", "SECURITY_POLICY_FILE", "TITLE",
            "TOOL_OPTS", "UMASK", "USE_NOHUP", "_JAVA_OPTIONS", "_RUNJAVA", "_RUNJDB");

    private File catalinaHome;
    private final File catalinaBase;
    private final int httpPort;
    private final int shutdownPort;
    private final String id = UUID.randomUUID().toString();
    private final Map<String,String> environment;
    private final List<LaunchedProcess> launched = new ArrayList<>();


    /**
     * Returns the Tomcat distribution under test, skipping the test if it has not been built.
     *
     * @return The CATALINA_HOME of the distribution under test
     */
    public static File getDistributionHome() {
        File home = LoggingBaseTest.getBuildDirectory().getAbsoluteFile();
        Assume.assumeTrue("Tomcat distribution not found at [" + home + "], run the deploy target first",
                new File(home, "bin/catalina" + SCRIPT_EXTENSION).isFile() &&
                new File(home, "bin/bootstrap.jar").isFile());
        return home;
    }


    /**
     * @return The major version of the JRE that runs the tests, which is also the JRE the scripts use
     */
    public static int getJavaVersion() {
        String version = System.getProperty("java.specification.version");
        if (version.startsWith("1.")) {
            // Java 8 and earlier
            version = version.substring(2);
        }
        return Integer.parseInt(version);
    }


    /**
     * Determines if the distribution supports running with a SecurityManager. Support was removed in Tomcat 11. The
     * distribution is checked, rather than the version, so the same test works in every branch.
     *
     * @return {@code true} if the distribution provides a security policy and the catalina script accepts the
     *             -security option
     *
     * @throws IOException If the catalina script cannot be read
     */
    public static boolean isSecurityManagerSupportedByDistribution() throws IOException {
        File home = getDistributionHome();
        return new File(home, "conf/catalina.policy").isFile() &&
                readFile(new File(home, "bin/catalina" + SCRIPT_EXTENSION)).contains("-security");
    }


    /**
     * @return {@code true} if the JRE that runs the tests, and the scripts, allows a SecurityManager to be enabled
     */
    public static boolean isSecurityManagerSupportedByJre() {
        return getJavaVersion() <= LAST_JAVA_VERSION_WITH_SECURITY_MANAGER;
    }


    /**
     * Creates a CATALINA_BASE in the given directory, which must not exist, populated from the distribution under
     * test.
     *
     * @param catalinaBase The directory to use for CATALINA_BASE
     *
     * @throws IOException If the CATALINA_BASE cannot be created
     */
    public TesterDistribution(File catalinaBase) throws IOException {
        this.catalinaHome = getDistributionHome();
        this.catalinaBase = catalinaBase.getAbsoluteFile();

        int[] ports = findFreePorts(2);
        httpPort = ports[0];
        shutdownPort = ports[1];

        createCatalinaBase();

        environment = new ProcessBuilder().environment();
        for (String name : SCRIPT_ENVIRONMENT) {
            removeEnvironment(name);
        }
        // JRE_HOME rather than JAVA_HOME as with Java 8 java.home is the JRE in the JDK
        putEnvironment("JRE_HOME", System.getProperty("java.home"));
        putEnvironment("CATALINA_HOME", catalinaHome.getPath());
        putEnvironment("CATALINA_BASE", this.catalinaBase.getPath());
        putEnvironment("JAVA_OPTS", getJavaOptions());
        // catalina.bat creates a marker file in TEMP. Use a TEMP per test so tests may run in parallel.
        File temp = new File(this.catalinaBase, "temp");
        putEnvironment("TEMP", temp.getPath());
        putEnvironment("TMP", temp.getPath());
    }


    private void createCatalinaBase() throws IOException {
        Assert.assertFalse("CATALINA_BASE [" + catalinaBase + "] already exists", catalinaBase.exists());
        Path base = catalinaBase.toPath();
        Path home = catalinaHome.toPath();

        copyDirectory(home.resolve("conf"), base.resolve("conf"));
        copyDirectory(home.resolve("webapps/ROOT"), base.resolve("webapps/ROOT"));
        for (String dir : new String[] { "bin", "lib", "logs", "temp", "work" }) {
            Files.createDirectories(base.resolve(dir));
        }

        File serverXml = base.resolve("conf/server.xml").toFile();
        String original = readFile(serverXml);
        String modified = original.replace("port=\"8005\"", "port=\"${" + SHUTDOWN_PORT_PROPERTY + "}\"")
                .replace("port=\"8080\"", "port=\"${" + HTTP_PORT_PROPERTY + "}\"");
        Assert.assertNotEquals("The default ports were not found in server.xml", original, modified);
        Assert.assertTrue("Unexpected shutdown command in server.xml",
                modified.contains("shutdown=\"" + SHUTDOWN_COMMAND + "\""));
        writeFile(serverXml, modified);
    }


    /**
     * Copies every web application of the distribution, not just ROOT, to the CATALINA_BASE.
     *
     * @throws IOException If the web applications cannot be copied
     */
    public void deployAllWebapps() throws IOException {
        File[] webapps = new File(getDistributionHome(), "webapps").listFiles(File::isDirectory);
        Assert.assertNotNull(webapps);
        for (File webapp : webapps) {
            Path target = catalinaBase.toPath().resolve("webapps").resolve(webapp.getName());
            if (!Files.exists(target)) {
                copyDirectory(webapp.toPath(), target);
            }
        }
    }


    /**
     * Copies the bin and lib directories of the distribution to the given directory and uses that as CATALINA_HOME for
     * the scripts started after this call.
     *
     * @param newHome The directory to use for CATALINA_HOME. It must not exist.
     *
     * @throws IOException If the copy fails
     */
    public void relocateCatalinaHome(File newHome) throws IOException {
        Assert.assertFalse(newHome.exists());
        Path source = getDistributionHome().toPath();
        copyDirectory(source.resolve("bin"), newHome.toPath().resolve("bin"));
        copyDirectory(source.resolve("lib"), newHome.toPath().resolve("lib"));
        catalinaHome = newHome.getAbsoluteFile();
        putEnvironment("CATALINA_HOME", catalinaHome.getPath());
    }


    /**
     * Copies the JRE that runs the tests to the given directory and uses the copy as JRE_HOME for the scripts started
     * after this call.
     * <p>
     * The JRE is copied rather than linked. The clean up after a test deletes the test directory recursively and that
     * follows symbolic links and junctions, so a link would cause the JRE itself to be deleted. Links within the JRE
     * are followed so the copy contains none.
     *
     * @param newJreHome The directory to copy the JRE to. It must not exist.
     *
     * @throws IOException If the copy fails
     */
    public void copyJreHome(File newJreHome) throws IOException {
        Assert.assertFalse(newJreHome.exists());
        Path source = new File(System.getProperty("java.home")).toPath();
        Path target = newJreHome.toPath();
        try (Stream<Path> paths = Files.walk(source, FileVisitOption.FOLLOW_LINKS)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path dest = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    // Follows links and preserves the executable bit of the binaries
                    Files.copy(path, dest, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        putEnvironment("JRE_HOME", newJreHome.getAbsolutePath());
    }


    /**
     * Removes, without following them, any symbolic links and junctions in the given directory tree so that a
     * recursive delete of the tree cannot delete files outside of it.
     *
     * @param root The root of the directory tree
     *
     * @throws IOException If a link cannot be removed
     */
    public static void removeLinks(File root) throws IOException {
        if (!root.exists()) {
            return;
        }
        List<Path> links = new ArrayList<>();
        Files.walkFileTree(root.toPath(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // On Windows a junction is reported as a directory that is also "other" (a reparse point)
                if (!dir.equals(root.toPath()) && (attrs.isSymbolicLink() || attrs.isOther())) {
                    links.add(dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                // walkFileTree does not follow links so a symbolic link is visited as a file
                if (attrs.isSymbolicLink() || attrs.isOther()) {
                    links.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
        for (Path link : links) {
            // Removes the link, not the target
            Files.delete(link);
            Assert.assertFalse("Failed to remove link [" + link + "]", Files.exists(link, LinkOption.NOFOLLOW_LINKS));
        }
    }


    private static void copyDirectory(Path source, Path target) throws IOException {
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path dest = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    Files.copy(path, dest, StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
    }


    /*
     * Allocates all the ports at once so they are guaranteed to be distinct.
     */
    private static int[] findFreePorts(int count) throws IOException {
        ServerSocket[] sockets = new ServerSocket[count];
        try {
            int[] ports = new int[count];
            for (int i = 0; i < count; i++) {
                sockets[i] = new ServerSocket(0);
                ports[i] = sockets[i].getLocalPort();
            }
            return ports;
        } finally {
            for (ServerSocket socket : sockets) {
                if (socket != null) {
                    socket.close();
                }
            }
        }
    }


    public static String readFile(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }


    public static void writeFile(File file, String content) throws IOException {
        Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }


    public File getCatalinaHome() {
        return catalinaHome;
    }


    public File getCatalinaBase() {
        return catalinaBase;
    }


    public int getHttpPort() {
        return httpPort;
    }


    /**
     * The JVM options that configure the ports used in the server.xml of this CATALINA_BASE. They also tag the JVM
     * (see {@link #cleanUp()}) and set the locale so the log messages are not localised and tests may check for them.
     *
     * @return The options to add to JAVA_OPTS
     */
    public String getJavaOptions() {
        return "-D" + HTTP_PORT_PROPERTY + "=" + httpPort + " -D" + SHUTDOWN_PORT_PROPERTY + "=" + shutdownPort +
                " -D" + ID_PROPERTY + "=" + id + " -Duser.language=en -Duser.country=US";
    }


    /**
     * Provides access to the environment used for every script started after the change. Use
     * {@link #putEnvironment(String, String)} and {@link #removeEnvironment(String)} to modify it as they take account
     * of names being case insensitive on Windows.
     *
     * @return The environment
     */
    public Map<String,String> getEnvironment() {
        return environment;
    }


    /**
     * Removes a variable from the environment used for scripts. On Windows, where the names of environment variables
     * are case insensitive but the map returned by {@link ProcessBuilder#environment()} is not, every variable with the
     * name in any case is removed.
     *
     * @param name The name of the variable
     */
    public void removeEnvironment(String name) {
        if (WINDOWS) {
            environment.keySet().removeIf(name::equalsIgnoreCase);
        } else {
            environment.remove(name);
        }
    }


    /**
     * Sets a variable in the environment used for scripts, replacing any variable with the same name in any case on
     * Windows.
     *
     * @param name  The name of the variable
     * @param value The value
     */
    public void putEnvironment(String name, String value) {
        removeEnvironment(name);
        environment.put(name, value);
    }


    /**
     * @param name The name of a script in the bin directory of the distribution, without the extension
     *
     * @return The script for the current platform
     */
    public File getScript(String name) {
        return new File(catalinaHome, "bin/" + name + SCRIPT_EXTENSION);
    }


    private ProcessBuilder createProcessBuilder(File scriptFile, String... args) {
        Assert.assertTrue("Script [" + scriptFile + "] not found", scriptFile.isFile());
        List<String> command = new ArrayList<>();
        if (WINDOWS) {
            /*
             * Without call, cmd.exe removes the quotes around a script path that contains spaces or parentheses and
             * fails to find the script.
             */
            command.add("cmd.exe");
            command.add("/c");
            command.add("call");
        }
        command.add(scriptFile.getPath());
        command.addAll(Arrays.asList(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(catalinaBase);
        pb.environment().clear();
        pb.environment().putAll(environment);
        pb.redirectErrorStream(true);
        pb.redirectInput(ProcessBuilder.Redirect.from(new File(WINDOWS ? "NUL" : "/dev/null")));
        return pb;
    }


    /**
     * Starts a script and returns without waiting for it to complete. The process is stopped by {@link #cleanUp()}
     * if it is still running.
     *
     * @param script The name of the script, without the extension
     * @param args   The arguments to pass to the script
     *
     * @return The started process
     *
     * @throws IOException If the script cannot be started
     */
    public LaunchedProcess launch(String script, String... args) throws IOException {
        return launch(getScript(script), args);
    }


    /**
     * Starts a script given by its path and returns without waiting for it to complete.
     *
     * @param scriptFile The script
     * @param args       The arguments to pass to the script
     *
     * @return The started process
     *
     * @throws IOException If the script cannot be started
     */
    public LaunchedProcess launch(File scriptFile, String... args) throws IOException {
        LaunchedProcess p = new LaunchedProcess(createProcessBuilder(scriptFile, args).start(), scriptFile.getName(),
                args);
        launched.add(p);
        return p;
    }


    /**
     * Runs a script to completion.
     *
     * @param script The name of the script, without the extension
     * @param args   The arguments to pass to the script
     *
     * @return The completed process
     *
     * @throws IOException          If the script cannot be started
     * @throws InterruptedException If interrupted while waiting for the script to complete
     */
    public LaunchedProcess run(String script, String... args) throws IOException, InterruptedException {
        LaunchedProcess p = launch(script, args);
        p.waitForExit();
        return p;
    }


    /**
     * Waits for Tomcat to respond to a request for the given path, failing if it does not do so or if the given
     * process, the one that is expected to be Tomcat, ends first.
     *
     * @param path     The path to request
     * @param expected The expected status code
     * @param tomcat   The process that runs Tomcat, or {@code null} if it is not known
     *
     * @throws InterruptedException If interrupted while waiting
     */
    public void waitForHttp(String path, int expected, LaunchedProcess tomcat) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        String lastError = null;
        while (System.nanoTime() < deadline) {
            if (tomcat != null && !tomcat.isAlive()) {
                Assert.fail("Tomcat exited with [" + tomcat.exitValue() + "] before responding\n" + getDiagnostics());
            }
            try {
                Assert.assertEquals("Unexpected status for [" + path + "]\n" + getDiagnostics(), expected,
                        getStatus(path));
                return;
            } catch (IOException ioe) {
                lastError = ioe.toString();
            }
            Thread.sleep(200);
        }
        Assert.fail("Tomcat did not respond on port [" + httpPort + "], last error [" + lastError + "]\n" +
                getDiagnostics());
    }


    /**
     * Requests the given path from the running Tomcat instance.
     *
     * @param path The path to request
     *
     * @return The status code of the response
     *
     * @throws IOException If the request fails
     */
    public int getStatus(String path) throws IOException {
        HttpURLConnection conn =
                (HttpURLConnection) URI.create("http://localhost:" + httpPort + path).toURL().openConnection();
        conn.setConnectTimeout(1000);
        // The first request for a JSP compiles it
        conn.setReadTimeout((int) TimeUnit.SECONDS.toMillis(TIMEOUT_SECONDS));
        conn.setInstanceFollowRedirects(false);
        try {
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }


    /**
     * Determines if the process with the given ID is running. Only supported on platforms other than Windows.
     *
     * @param pid The process ID
     *
     * @return {@code true} if the process with the given ID is running
     *
     * @throws IOException          If the check cannot be made
     * @throws InterruptedException If interrupted while waiting for the check
     */
    public static boolean isAlive(String pid) throws IOException, InterruptedException {
        return signal("0", pid);
    }


    /**
     * Waits for the process with the given ID to end. Only supported on platforms other than Windows.
     *
     * @param pid The process ID
     *
     * @return {@code true} if the process ended before the time out
     *
     * @throws IOException          If the check cannot be made
     * @throws InterruptedException If interrupted while waiting
     */
    public static boolean waitForExit(String pid) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (isAlive(pid)) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(100);
        }
        return true;
    }


    /*
     * Process IDs are not available from the Process API in Java 8 so use kill.
     */
    private static boolean signal(String signal, String pid) throws IOException, InterruptedException {
        Process p = new ProcessBuilder("kill", "-" + signal, pid).redirectErrorStream(true).start();
        readAll(p.getInputStream());
        return p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS) && p.exitValue() == 0;
    }


    /**
     * Reads a stream to the end.
     *
     * @param is The stream to read
     *
     * @return The content of the stream, decoded with the platform default character set
     *
     * @throws IOException If the stream cannot be read
     */
    public static String readAll(InputStream is) throws IOException {
        return new String(readAllBytes(is), Charset.defaultCharset());
    }


    /**
     * Reads a stream to the end.
     *
     * @param is The stream to read
     *
     * @return The content of the stream
     *
     * @throws IOException If the stream cannot be read
     */
    public static byte[] readAllBytes(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int read;
        while ((read = is.read(buf)) > 0) {
            baos.write(buf, 0, read);
        }
        return baos.toByteArray();
    }


    /**
     * @return The contents of the log files of this CATALINA_BASE
     */
    public String getLogs() {
        StringBuilder sb = new StringBuilder();
        File[] logs = new File(catalinaBase, "logs").listFiles();
        if (logs != null) {
            for (File log : logs) {
                sb.append("---- ").append(log.getName()).append(" ----\n");
                try {
                    sb.append(new String(Files.readAllBytes(log.toPath()), Charset.defaultCharset())).append('\n');
                } catch (IOException ioe) {
                    sb.append(ioe).append('\n');
                }
            }
        }
        return sb.toString();
    }


    /**
     * @return The output of every script started, and the contents of the log files of this CATALINA_BASE, for use
     *             in failure messages
     */
    public String getDiagnostics() {
        StringBuilder sb = new StringBuilder();
        for (LaunchedProcess p : launched) {
            sb.append("---- Output of ").append(p.getDescription()).append(" ----\n");
            sb.append(p.getOutput()).append('\n');
        }
        sb.append(getLogs());
        return sb.toString();
    }


    /**
     * Stops any Tomcat instance started for this CATALINA_BASE and kills every process started by this instance
     * that is still running, including any process named in the file given by the CATALINA_PID environment variable.
     */
    public void cleanUp() {
        // Stops Tomcat however it was started. On Windows killing cmd.exe does not kill the JVM it started.
        sendShutdownCommand();

        String pid = null;
        String pidFile = environment.get("CATALINA_PID");
        if (pidFile != null && !WINDOWS) {
            try {
                pid = readFile(new File(pidFile)).trim();
            } catch (IOException ioe) {
                // No PID file
            }
        }

        try {
            boolean killed = false;
            for (LaunchedProcess p : launched) {
                if (!p.process.waitFor(TIMEOUT_SECONDS / 2, TimeUnit.SECONDS)) {
                    if (WINDOWS && !killed) {
                        // Did not respond to the shutdown command. Kill the JVM cmd.exe started.
                        killTaggedJvms();
                        killed = true;
                    }
                    p.process.destroyForcibly().waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                }
            }
            if (pid != null && !pid.isEmpty() && !waitForExit(pid)) {
                signal("9", pid);
            }
        } catch (IOException | InterruptedException e) {
            // Ignore. Nothing more can be done.
        }
        launched.clear();
    }


    private void sendShutdownCommand() {
        try (Socket socket = new Socket(InetAddress.getByName("localhost"), shutdownPort)) {
            OutputStream os = socket.getOutputStream();
            os.write(SHUTDOWN_COMMAND.getBytes(StandardCharsets.US_ASCII));
            os.flush();
        } catch (IOException ioe) {
            // Tomcat is not running
        }
    }


    /*
     * Kills every java.exe started with the ID of this instance on its command line. Windows only.
     */
    private void killTaggedJvms() throws IOException, InterruptedException {
        String script = "$f = 'Name = ''java.exe'' AND CommandLine LIKE ''%" + id + "%'''; " +
                "Get-CimInstance Win32_Process -Filter $f | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }";
        Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script)
                .redirectErrorStream(true).start();
        readAll(p.getInputStream());
        p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }


    /**
     * A script started by {@link TesterDistribution}, with its output captured.
     */
    public static class LaunchedProcess {

        private final Process process;
        private final String description;
        private final StringBuffer output = new StringBuffer();
        private final Thread reader;

        LaunchedProcess(Process process, String script, String... args) {
            this.process = process;
            this.description = script + " " + String.join(" ", args);
            reader = new Thread(() -> {
                byte[] buf = new byte[4096];
                try (InputStream is = process.getInputStream()) {
                    int read;
                    while ((read = is.read(buf)) > 0) {
                        output.append(new String(buf, 0, read, Charset.defaultCharset()));
                    }
                } catch (IOException ignore) {
                    // Process ended
                }
            }, "Output-" + description);
            reader.setDaemon(true);
            reader.start();
        }

        public String getDescription() {
            return description;
        }

        public boolean isAlive() {
            return process.isAlive();
        }

        public int exitValue() {
            return process.exitValue();
        }

        /**
         * Waits for the process to end, failing if it does not do so within the time out.
         *
         * @return The exit value
         *
         * @throws InterruptedException If interrupted while waiting
         */
        public int waitForExit() throws InterruptedException {
            Assert.assertTrue("[" + description + "] did not complete within [" + TIMEOUT_SECONDS + "] seconds\n" +
                    getOutput(), process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            // Collect the remaining output
            reader.join(TimeUnit.SECONDS.toMillis(5));
            return process.exitValue();
        }

        public String getOutput() {
            return output.toString();
        }
    }
}
