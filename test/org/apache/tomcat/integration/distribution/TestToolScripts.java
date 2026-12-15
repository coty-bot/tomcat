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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import org.apache.catalina.util.ServerInfo;
import org.apache.tomcat.integration.distribution.TesterDistribution.LaunchedProcess;

/**
 * Tests the scripts of the distribution other than those that start and stop Tomcat.
 */
public class TestToolScripts extends DistributionBaseTest {

    @Test
    public void testVersion() throws Exception {
        TesterDistribution dist = getDistribution();
        LaunchedProcess version = dist.run("version");
        String output = version.getOutput();
        Assert.assertEquals(output, 0, version.exitValue());
        Assert.assertTrue(output, output.contains("Server number:  " + ServerInfo.getServerNumber()));
        Assert.assertTrue(output, output.contains("JVM Version:"));
    }


    @Test
    public void testDigest() throws Exception {
        TesterDistribution dist = getDistribution();
        LaunchedProcess digest = dist.run("digest", "-a", "SHA-256", "tomcat");
        String output = digest.getOutput();
        Assert.assertEquals(output, 0, digest.exitValue());
        Assert.assertTrue(output, output.contains("tomcat:"));
    }


    @Test
    public void testMakebase() throws Exception {
        TesterDistribution dist = getDistribution();
        File newBase = new File(dist.getCatalinaBase().getParentFile(), "new base");

        LaunchedProcess makebase = dist.run("makebase", newBase.getPath());
        Assert.assertEquals(makebase.getOutput(), 0, makebase.exitValue());
        for (String dir : new String[] { "bin", "conf", "lib", "logs", "temp", "webapps", "work" }) {
            Assert.assertTrue("Missing [" + dir + "]\n" + makebase.getOutput(), new File(newBase, dir).isDirectory());
        }
        Assert.assertTrue(new File(newBase, "conf/server.xml").isFile());

        // The new CATALINA_BASE must be usable
        dist.putEnvironment("CATALINA_BASE", newBase.getPath());
        LaunchedProcess configtest = dist.run("configtest");
        Assert.assertEquals(configtest.getOutput(), 0, configtest.exitValue());
    }


    /*
     * Checks the syntax of every shell script with each of the POSIX shells that is available. The scripts use
     * #!/bin/sh so must not depend on the features of any particular shell.
     */
    @Test
    public void testShellScriptSyntax() throws Exception {
        Assume.assumeFalse("The shell scripts are not used on Windows", TesterDistribution.WINDOWS);

        File[] scripts = new File(TesterDistribution.getDistributionHome(), "bin").listFiles(
                (dir, name) -> name.endsWith(".sh"));
        Assert.assertNotNull(scripts);
        Assert.assertTrue("No shell scripts found", scripts.length > 0);

        List<String> shells = new ArrayList<>();
        for (String shell : new String[] { "/bin/sh", "/bin/dash", "/bin/bash", "/bin/ksh", "/bin/zsh" }) {
            if (new File(shell).canExecute()) {
                shells.add(shell);
            }
        }

        List<String> failures = new ArrayList<>();
        for (File script : scripts) {
            if (!script.canExecute()) {
                failures.add(script.getName() + " is not executable");
            }
            for (String shell : shells) {
                List<String> command = new ArrayList<>();
                command.add(shell);
                if (shell.endsWith("bash")) {
                    command.add("--posix");
                }
                command.add("-n");
                command.add(script.getPath());
                Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
                String output = TesterDistribution.readAll(p.getInputStream());
                Assert.assertTrue(p.waitFor(30, TimeUnit.SECONDS));
                if (p.exitValue() != 0) {
                    failures.add(String.join(" ", command) + ": " + output);
                }
            }
        }
        Assert.assertTrue("Shells used " + shells + "\n" + String.join("\n", failures), failures.isEmpty());
    }
}
