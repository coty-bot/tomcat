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

import java.io.File;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import org.apache.tomcat.integration.distribution.TesterDistribution.LaunchedProcess;

/**
 * Tests starting and stopping Tomcat with the catalina, startup and shutdown scripts of the distribution.
 */
public class TestCatalinaScript extends DistributionBaseTest {

    /*
     * Parentheses are a common source of problems in batch files, e.g. "C:\Program Files (x86)"
     */
    private static final String SPECIAL_DIR_SUFFIX = TesterDistribution.WINDOWS ? " (x86)" : "";

    private static final String UNKNOWN_JVM_OPTION = "-XX:+TomcatTestUnknownOption";
    private static final String UNKNOWN_JVM_OPTION_ERROR = "Unrecognized VM option";


    @Test
    public void testRunAndStop() throws Exception {
        doTestRunAndStop(getDistribution());
    }


    @Test
    public void testRunAndStopWithSpacesInCatalinaBase() throws Exception {
        doTestRunAndStop(getDistribution("catalina base" + SPECIAL_DIR_SUFFIX));
    }


    @Test
    public void testRunAndStopWithSpacesInCatalinaHome() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.relocateCatalinaHome(new File(getTestDirectory(), "catalina home" + SPECIAL_DIR_SUFFIX));
        doTestRunAndStop(dist);
    }


    @Test
    public void testRunAndStopWithSpacesInJreHome() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.copyJreHome(new File(getTestDirectory(), "java home" + SPECIAL_DIR_SUFFIX));
        doTestRunAndStop(dist);
    }


    /*
     * Without CATALINA_HOME the scripts derive it from their own location. Use a path that is not normalised and a
     * working directory, CATALINA_BASE, that is unrelated to CATALINA_HOME.
     */
    @Test
    public void testRunAndStopWithoutCatalinaHome() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.removeEnvironment("CATALINA_HOME");
        File script = new File(dist.getCatalinaHome(), "bin/../bin/catalina" + TesterDistribution.SCRIPT_EXTENSION);
        LaunchedProcess tomcat = doTestRunAndStop(dist, script, null);
        // Logged by the VersionLoggerListener
        String expected = dist.getCatalinaHome().getCanonicalPath();
        boolean found = false;
        for (String line : tomcat.getOutput().split("\r?\n")) {
            if (line.contains("CATALINA_HOME:") && line.trim().endsWith(expected)) {
                found = true;
                break;
            }
        }
        Assert.assertTrue("CATALINA_HOME [" + expected + "] not logged\n" + tomcat.getOutput(), found);
    }


    /*
     * Deploys all the web applications provided with Tomcat.
     */
    @Test
    public void testRunAndStopWithAllWebapps() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.deployAllWebapps();
        doTestRunAndStop(dist, null, TestCatalinaScript::checkWebapps);
    }


    /*
     * Starts Tomcat, with all the web applications provided with Tomcat, using the default security policy of the
     * distribution. Only applies to versions of Tomcat that support a SecurityManager (up to 10.1.x) running on a JRE
     * that allows one to be enabled (up to Java 23).
     */
    @Test
    public void testRunAndStopWithSecurityManager() throws Exception {
        Assume.assumeTrue("The distribution does not support a SecurityManager",
                TesterDistribution.isSecurityManagerSupportedByDistribution());
        Assume.assumeTrue("Java " + TesterDistribution.getJavaVersion() + " does not support a SecurityManager",
                TesterDistribution.isSecurityManagerSupportedByJre());

        TesterDistribution dist = getDistribution();
        dist.deployAllWebapps();
        /*
         * With a SecurityManager deployXML defaults to false so the web applications that provide a
         * META-INF/context.xml (docs, examples, manager and host-manager) would not be deployed. The web applications
         * provided with Tomcat are trusted and the aim is to check the default policy allows them to run.
         */
        File serverXml = new File(dist.getCatalinaBase(), "conf/server.xml");
        String xml = TesterDistribution.readFile(serverXml);
        String hostAttributes = "unpackWARs=\"true\" autoDeploy=\"true\"";
        Assert.assertTrue("Host element not found in server.xml", xml.contains(hostAttributes));
        TesterDistribution.writeFile(serverXml, xml.replace(hostAttributes, hostAttributes + " deployXML=\"true\""));

        LaunchedProcess tomcat = doTestRunAndStop(dist, null, TestCatalinaScript::checkWebapps, "-security");
        // The scripts only report the use of a SecurityManager on a terminal. Check the JVM arguments, which are logged
        // by the VersionLoggerListener, instead.
        Assert.assertTrue(tomcat.getOutput(), tomcat.getOutput().contains("-Djava.security.manager"));
    }


    private static void checkWebapps(TesterDistribution dist) throws Exception {
        assertStatus(dist, "/docs/", 200);
        assertStatus(dist, "/examples/", 200);
        // Compiles and runs a JSP that uses EL
        assertStatus(dist, "/examples/jsp/jsp2/el/basic-arithmetic.jsp", 200);
        // No users are configured
        assertStatus(dist, "/manager/html", 401);
        assertStatus(dist, "/host-manager/html", 401);
    }


    /*
     * setenv in CATALINA_BASE/bin is the only place the ports are configured so Tomcat can only start, and be stopped,
     * if setenv is used by both "catalina run" and "catalina stop".
     */
    @Test
    public void testSetenvInCatalinaBase() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.removeEnvironment("JAVA_OPTS");
        File setenv = new File(dist.getCatalinaBase(), "bin/setenv" + TesterDistribution.SCRIPT_EXTENSION);
        if (TesterDistribution.WINDOWS) {
            TesterDistribution.writeFile(setenv, "set \"JAVA_OPTS=" + dist.getJavaOptions() + "\"\r\n");
        } else {
            TesterDistribution.writeFile(setenv, "JAVA_OPTS=\"" + dist.getJavaOptions() + "\"\n");
        }
        doTestRunAndStop(dist);
    }


    /*
     * CATALINA_OPTS is only for the commands that start Tomcat. An option the JVM does not accept must not affect the
     * others.
     */
    @Test
    public void testCatalinaOptsOnlyUsedToStart() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.putEnvironment("CATALINA_OPTS", UNKNOWN_JVM_OPTION);

        LaunchedProcess version = dist.run("catalina", "version");
        Assert.assertEquals(version.getOutput(), 0, version.exitValue());
        Assert.assertFalse(version.getOutput(), version.getOutput().contains(UNKNOWN_JVM_OPTION_ERROR));

        LaunchedProcess configtest = dist.run("catalina", "configtest");
        Assert.assertEquals(configtest.getOutput(), 0, configtest.exitValue());

        LaunchedProcess stop = dist.run("catalina", "stop");
        Assert.assertTrue(stop.getOutput(), stop.getOutput().contains("Could not contact"));

        LaunchedProcess run = dist.launch("catalina", "run");
        run.waitForExit();
        Assert.assertTrue(run.getOutput(), run.getOutput().contains(UNKNOWN_JVM_OPTION_ERROR));
    }


    /*
     * JAVA_OPTS is used by every command that starts a JVM.
     */
    @Test
    public void testJavaOptsUsedByEveryCommand() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.putEnvironment("JAVA_OPTS", dist.getJavaOptions() + " " + UNKNOWN_JVM_OPTION);
        for (String command : new String[] { "version", "configtest", "stop", "run" }) {
            LaunchedProcess p = dist.run("catalina", command);
            Assert.assertTrue("[" + command + "]\n" + p.getOutput(),
                    p.getOutput().contains(UNKNOWN_JVM_OPTION_ERROR));
        }
    }


    @Test
    public void testStartAndStopWithPidFile() throws Exception {
        Assume.assumeFalse("startup.bat starts Tomcat in a new console window and does not support CATALINA_PID",
                TesterDistribution.WINDOWS);

        TesterDistribution dist = getDistribution();
        File pidFile = new File(dist.getCatalinaBase(), "tomcat.pid");
        dist.putEnvironment("CATALINA_PID", pidFile.getPath());

        LaunchedProcess startup = dist.run("startup");
        Assert.assertEquals("startup failed\n" + dist.getDiagnostics(), 0, startup.exitValue());
        dist.waitForHttp("/", 200, null);

        Assert.assertTrue("CATALINA_PID file not created", pidFile.isFile());
        String pid = TesterDistribution.readFile(pidFile).trim();
        Assert.assertTrue("Process in CATALINA_PID file is not running", TesterDistribution.isAlive(pid));
        Assert.assertTrue("catalina.out not created", new File(dist.getCatalinaBase(), "logs/catalina.out").isFile());

        // A second start must be refused while the first instance is running
        LaunchedProcess secondStartup = dist.run("startup");
        Assert.assertNotEquals("Second startup was not refused\n" + dist.getDiagnostics(), 0,
                secondStartup.exitValue());
        Assert.assertTrue(secondStartup.getOutput(), TesterDistribution.isAlive(pid));

        // Wait for up to 30 seconds for the process to end
        LaunchedProcess shutdown = dist.run("shutdown", "30");
        Assert.assertEquals("shutdown failed\n" + dist.getDiagnostics(), 0, shutdown.exitValue());
        Assert.assertTrue("Tomcat process still running after shutdown\n" + dist.getDiagnostics(),
                TesterDistribution.waitForExit(pid));
        Assert.assertTrue("CATALINA_PID file not removed or emptied by shutdown",
                !pidFile.exists() || pidFile.length() == 0);
    }


    /*
     * Only the output is checked. Without CATALINA_PID, catalina.sh exits with zero even though the JVM it uses to
     * send the shutdown command exits with a non-zero value.
     */
    @Test
    public void testStopWhenNotRunning() throws Exception {
        TesterDistribution dist = getDistribution();
        LaunchedProcess stop = dist.run("catalina", "stop");
        Assert.assertTrue(stop.getOutput(), stop.getOutput().contains("Could not contact"));
    }


    @Test
    public void testStopWithMissingPidFile() throws Exception {
        Assume.assumeFalse("catalina.bat does not support CATALINA_PID", TesterDistribution.WINDOWS);

        TesterDistribution dist = getDistribution();
        dist.putEnvironment("CATALINA_PID", new File(dist.getCatalinaBase(), "tomcat.pid").getPath());
        LaunchedProcess stop = dist.run("catalina", "stop");
        Assert.assertEquals(stop.getOutput(), 1, stop.exitValue());
        Assert.assertTrue(stop.getOutput(), stop.getOutput().contains("Stop aborted"));
    }


    /*
     * The exit code is only checked for catalina.sh. catalina.bat exits with zero.
     */
    @Test
    public void testInvalidJreHome() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.putEnvironment("JRE_HOME", new File(getTestDirectory(), "no-such-jre").getPath());
        LaunchedProcess version = dist.run("catalina", "version");
        Assert.assertTrue(version.getOutput(),
                version.getOutput().contains("The JRE_HOME environment variable is not defined correctly"));
        if (!TesterDistribution.WINDOWS) {
            Assert.assertEquals(version.getOutput(), 1, version.exitValue());
        }
    }


    /*
     * The exit code is only checked for catalina.sh. catalina.bat exits with zero.
     */
    @Test
    public void testInvalidCatalinaHome() throws Exception {
        TesterDistribution dist = getDistribution();
        dist.putEnvironment("CATALINA_HOME", new File(getTestDirectory(), "no-such-home").getPath());
        LaunchedProcess version = dist.run("catalina", "version");
        if (TesterDistribution.WINDOWS) {
            Assert.assertTrue(version.getOutput(),
                    version.getOutput().contains("The CATALINA_HOME environment variable is not defined correctly"));
        } else {
            Assert.assertNotEquals(version.getOutput(), 0, version.exitValue());
            Assert.assertTrue(version.getOutput(), version.getOutput().contains("setclasspath.sh"));
        }
    }


    @Test
    public void testConfigtest() throws Exception {
        TesterDistribution dist = getDistribution();
        LaunchedProcess configtest = dist.run("configtest");
        Assert.assertEquals("configtest failed\n" + dist.getDiagnostics(), 0, configtest.exitValue());
    }


    @Test
    public void testConfigtestInvalidServerXml() throws Exception {
        TesterDistribution dist = getDistribution();
        File serverXml = new File(dist.getCatalinaBase(), "conf/server.xml");
        String xml = TesterDistribution.readFile(serverXml);
        // Remove the closing tag
        TesterDistribution.writeFile(serverXml, xml.replace("</Server>", ""));

        LaunchedProcess configtest = dist.run("configtest");
        Assert.assertNotEquals("configtest passed an invalid server.xml\n" + dist.getDiagnostics(), 0,
                configtest.exitValue());
    }
}
