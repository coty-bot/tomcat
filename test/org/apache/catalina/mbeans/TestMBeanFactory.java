/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.catalina.mbeans;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.management.MBeanException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.RuntimeOperationsException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import org.apache.catalina.Container;
import org.apache.catalina.Context;
import org.apache.catalina.LifecycleState;
import org.apache.catalina.Realm;
import org.apache.catalina.Valve;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.core.StandardContext;
import org.apache.catalina.core.StandardHost;
import org.apache.catalina.realm.MemoryRealm;
import org.apache.catalina.session.StandardManager;
import org.apache.catalina.startup.HostConfig;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.startup.TomcatBaseTest;
import org.apache.catalina.valves.ValveBase;
import org.apache.tomcat.util.buf.ByteChunk;
import org.apache.tomcat.util.modeler.Registry;

/**
 * Tests the operations of {@link MBeanFactory} the way a JMX client uses them: by invoking them through the
 * {@link MBeanServer} and checking the effect on the running server.
 */
public class TestMBeanFactory extends TomcatBaseTest {

    private static final String DOMAIN = "Tomcat";
    private static final String SERVICE = DOMAIN + ":type=Service";
    private static final String HOST = DOMAIN + ":type=Host,host=localhost";
    private static final String VALVE_HEADER = "X-Test-MBeanFactory";

    private MBeanServer mbeanServer;
    private ObjectName factory;


    @Before
    @Override
    public void setUp() throws Exception {
        super.setUp();
        mbeanServer = Registry.getRegistry(null).getMBeanServer();
        factory = new ObjectName(DOMAIN + ":type=MBeanFactory");
    }


    @Test
    public void testHttpConnectorWithAddress() throws Exception {
        doTestHttpConnector("127.0.0.1");
    }


    @Test
    public void testHttpConnectorWithoutAddress() throws Exception {
        doTestHttpConnector(null);
    }


    private void doTestHttpConnector(String address) throws Exception {
        startWithRootContext();
        int port = getFreePort();

        String name = (String) invoke("createHttpConnector", SERVICE, address, Integer.valueOf(port));
        Assert.assertTrue(name, mbeanServer.isRegistered(new ObjectName(name)));
        assertHelloWorld("http://127.0.0.1:" + port + "/");

        invoke("removeConnector", name);
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
        try {
            getUrl("http://127.0.0.1:" + port + "/");
            Assert.fail("The removed connector is still accepting requests");
        } catch (IOException expected) {
            // The connector has been removed
        }
        // The original connector is not affected
        assertHelloWorld("http://localhost:" + getPort() + "/");
    }


    @Test
    public void testHost() throws Exception {
        startWithRootContext();
        File appBase = new File(getTemporaryDirectory(), "mbeanfactory-host");
        addDeleteOnTearDown(appBase);
        Assert.assertTrue(appBase.mkdirs());

        String name = (String) invoke("createStandardHost", SERVICE, "mbeanfactory", appBase.getAbsolutePath(),
                Boolean.FALSE, Boolean.FALSE, Boolean.FALSE, Boolean.FALSE);
        Assert.assertEquals(DOMAIN + ":type=Host,host=mbeanfactory", name);
        Container host = getTomcatInstance().getEngine().findChild("mbeanfactory");
        Assert.assertNotNull(host);
        Assert.assertEquals(LifecycleState.STARTED, host.getState());
        Assert.assertTrue(mbeanServer.isRegistered(new ObjectName(name)));

        invoke("removeHost", name);
        Assert.assertNull(getTomcatInstance().getEngine().findChild("mbeanfactory"));
        // The host and its valves have been unregistered
        Assert.assertTrue(mbeanServer.queryNames(new ObjectName(DOMAIN + ":host=mbeanfactory,*"), null).isEmpty());
    }


    @Test
    public void testContextWithoutDeployer() throws Exception {
        startWithRootContext();
        doTestContext();
    }


    @Test
    public void testContextWithDeployer() throws Exception {
        ((StandardHost) getTomcatInstance().getHost()).addLifecycleListener(new HostConfig());
        startWithRootContext();
        Assert.assertTrue(mbeanServer.isRegistered(getDeployer()));
        doTestContext();
    }


    private void doTestContext() throws Exception {
        File docBase = createDocBase("factory");

        String name = (String) invoke("createStandardContext", HOST, "/factory", docBase.getAbsolutePath());
        Assert.assertTrue(name, mbeanServer.isRegistered(new ObjectName(name)));
        Assert.assertEquals("factory", getUrl("http://localhost:" + getPort() + "/factory/index.txt").toString());

        invoke("removeContext", name);
        Assert.assertNull(getTomcatInstance().getHost().findChild("/factory"));
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
        // The request is now handled by the ROOT context
        assertHelloWorld("http://localhost:" + getPort() + "/factory/index.txt");
    }


    @Test
    public void testContextServicedByAnotherComponent() throws Exception {
        ((StandardHost) getTomcatInstance().getHost()).addLifecycleListener(new HostConfig());
        startWithRootContext();
        File docBase = createDocBase("busy");
        ObjectName deployer = getDeployer();

        // Another component, such as the Manager application, is working on the context
        Assert.assertEquals(Boolean.TRUE, invokeDeployer(deployer, "tryAddServiced", "/busy"));
        try {
            invoke("createStandardContext", HOST, "/busy", docBase.getAbsolutePath());
            Assert.fail("The context was created while it was being serviced by another component");
        } catch (RuntimeOperationsException e) {
            Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
        }
        Assert.assertNull(getTomcatInstance().getHost().findChild("/busy"));
        invokeDeployer(deployer, "removeServiced", "/busy");

        String name = (String) invoke("createStandardContext", HOST, "/busy", docBase.getAbsolutePath());

        Assert.assertEquals(Boolean.TRUE, invokeDeployer(deployer, "tryAddServiced", "/busy"));
        try {
            invoke("removeContext", name);
            Assert.fail("The context was removed while it was being serviced by another component");
        } catch (RuntimeOperationsException e) {
            Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
        }
        Assert.assertEquals("busy", getUrl("http://localhost:" + getPort() + "/busy/index.txt").toString());
        invokeDeployer(deployer, "removeServiced", "/busy");

        invoke("removeContext", name);
        Assert.assertNull(getTomcatInstance().getHost().findChild("/busy"));
    }


    @Test
    public void testValveOnHost() throws Exception {
        startWithRootContext();
        doTestValve(HOST);
    }


    private void doTestValve(String parent) throws Exception {
        String name = (String) invoke("createValve", HeaderValve.class.getName(), parent);
        Assert.assertNotNull(name);
        Assert.assertTrue(name, mbeanServer.isRegistered(new ObjectName(name)));
        Assert.assertEquals("true", getValveHeader());

        invoke("removeValve", name);
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
        Assert.assertNull(getValveHeader());
    }


    @Test
    public void testRealmOnHost() throws Exception {
        startWithRootContext();
        writeUsersFile();
        Container host = getTomcatInstance().getHost();
        Realm engineRealm = getTomcatInstance().getEngine().getRealm();

        String name = (String) invoke("createMemoryRealm", HOST);
        Assert.assertNotNull(name);
        Realm realm = host.getRealm();
        Assert.assertTrue(realm instanceof MemoryRealm);
        Assert.assertTrue(name, mbeanServer.isRegistered(new ObjectName(name)));

        invoke("removeRealm", name);
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
        // Without its own realm, the host uses the realm of the engine
        Assert.assertSame(engineRealm, host.getRealm());
    }


    @Test
    public void testValveOnContext() throws Exception {
        Context ctx = startWithRootContext();
        doTestValve(getName(ctx));
        for (Valve valve : ctx.getPipeline().getValves()) {
            Assert.assertFalse(valve instanceof HeaderValve);
        }
    }


    @Test
    public void testRealmOnContext() throws Exception {
        Context ctx = startWithRootContext();
        writeUsersFile();
        Container host = getTomcatInstance().getHost();
        // Give the host a realm of its own that must not be affected
        String hostRealmName = (String) invoke("createMemoryRealm", HOST);
        Realm hostRealm = host.getRealm();

        String name = (String) invoke("createMemoryRealm", getName(ctx));
        Assert.assertNotNull(name);
        Assert.assertNotEquals(hostRealmName, name);
        Realm contextRealm = ctx.getRealm();
        Assert.assertTrue(contextRealm instanceof MemoryRealm);
        Assert.assertNotSame(hostRealm, contextRealm);

        invoke("removeRealm", name);
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
        Assert.assertSame(hostRealm, host.getRealm());
        // Without its own realm, the context uses the realm of the host
        Assert.assertSame(hostRealm, ctx.getRealm());
        Assert.assertTrue(mbeanServer.isRegistered(new ObjectName(hostRealmName)));
    }


    @Test
    public void testManagerOnContext() throws Exception {
        Context ctx = startWithRootContext();

        String name = (String) invoke("createStandardManager", getName(ctx));
        Assert.assertNotNull(name);
        Assert.assertTrue(ctx.getManager() instanceof StandardManager);
        Assert.assertTrue(name, mbeanServer.isRegistered(new ObjectName(name)));

        invoke("removeManager", name);
        Assert.assertNull(ctx.getManager());
        Assert.assertFalse(name, mbeanServer.isRegistered(new ObjectName(name)));
    }


    @Test
    public void testServiceEngine() throws Exception {
        startWithRootContext();

        String name = (String) invoke("createStandardServiceEngine", "mbeanfactory", "localhost", "");
        Assert.assertEquals("mbeanfactory:type=Engine", name);
        Assert.assertNotNull(getTomcatInstance().getServer().findService("mbeanfactory"));
        ObjectName service = new ObjectName("mbeanfactory:type=Service");
        Assert.assertTrue(mbeanServer.isRegistered(service));

        invoke("removeService", service.toString());
        Assert.assertNull(getTomcatInstance().getServer().findService("mbeanfactory"));
        Assert.assertTrue(mbeanServer.queryNames(new ObjectName("mbeanfactory:*"), null).isEmpty());
        // The original service is not affected
        assertHelloWorld("http://localhost:" + getPort() + "/");
    }


    @Test
    public void testOperationsOnUnknownParent() throws Exception {
        startWithRootContext();
        try {
            invoke("createValve", HeaderValve.class.getName(), DOMAIN + ":type=Host,host=unknown");
            Assert.fail("A valve was created for a host that does not exist");
        } catch (RuntimeOperationsException e) {
            Assert.assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalArgumentException);
        }
        try {
            invoke("createHttpConnector", "unknown:type=Service", null, Integer.valueOf(getFreePort()));
            Assert.fail("A connector was created for a service that does not exist");
        } catch (MBeanException expected) {
            // The service does not exist
        }
    }


    private Context startWithRootContext() throws Exception {
        Tomcat tomcat = getTomcatInstance();
        Context ctx = getProgrammaticRootContext();
        Tomcat.addServlet(ctx, "hello", new HelloWorldServlet());
        ctx.addServletMapping("/", "hello");
        tomcat.start();
        return ctx;
    }


    private static void assertHelloWorld(String url) throws IOException {
        String body = getUrl(url).toString();
        Assert.assertTrue(body, body.contains("Hello World"));
    }


    private Object invoke(String operation, Object... params) throws Exception {
        String[] signature = new String[params.length];
        Object[] values = params;
        for (int i = 0; i < params.length; i++) {
            if (params[i] instanceof Integer) {
                signature[i] = "int";
            } else if (params[i] instanceof Boolean) {
                signature[i] = "boolean";
            } else {
                signature[i] = String.class.getName();
            }
        }
        return mbeanServer.invoke(factory, operation, values, signature);
    }


    private static String getName(Context ctx) {
        return ((StandardContext) ctx).getObjectName().toString();
    }


    private Object invokeDeployer(ObjectName deployer, String operation, String name) throws Exception {
        return mbeanServer.invoke(deployer, operation, new Object[] { name }, new String[] { String.class.getName() });
    }


    private ObjectName getDeployer() throws Exception {
        return new ObjectName(DOMAIN + ":type=Deployer,host=localhost");
    }


    private File createDocBase(String content) throws IOException {
        File docBase = new File(getTemporaryDirectory(), "mbeanfactory-" + content);
        addDeleteOnTearDown(docBase);
        File webInf = new File(docBase, "WEB-INF");
        Assert.assertTrue(webInf.mkdirs());
        // There is no conf/web.xml so the default servlet has to be declared
        Files.write(new File(webInf, "web.xml").toPath(),
                ("<web-app xmlns=\"https://jakarta.ee/xml/ns/jakartaee\" version=\"6.0\" metadata-complete=\"true\">" +
                        "<servlet><servlet-name>default</servlet-name>" +
                        "<servlet-class>org.apache.catalina.servlets.DefaultServlet</servlet-class></servlet>" +
                        "<servlet-mapping><servlet-name>default</servlet-name><url-pattern>/</url-pattern>" +
                        "</servlet-mapping></web-app>").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(docBase, "index.txt").toPath(), content.getBytes(StandardCharsets.UTF_8));
        return docBase;
    }


    private void writeUsersFile() throws IOException {
        // The default location used by MemoryRealm
        File conf = new File(getTemporaryDirectory(), "conf");
        addDeleteOnTearDown(conf);
        Assert.assertTrue(conf.isDirectory() || conf.mkdirs());
        Files.write(new File(conf, "tomcat-users.xml").toPath(),
                "<tomcat-users><user username=\"test\" password=\"test\" roles=\"test\"/></tomcat-users>"
                        .getBytes(StandardCharsets.UTF_8));
    }


    private String getValveHeader() throws IOException {
        Map<String,List<String>> headers = new HashMap<>();
        int rc = getUrl("http://localhost:" + getPort() + "/", new ByteChunk(), headers);
        Assert.assertEquals(HttpServletResponse.SC_OK, rc);
        for (Map.Entry<String,List<String>> header : headers.entrySet()) {
            if (VALVE_HEADER.equalsIgnoreCase(header.getKey())) {
                return header.getValue().get(0);
            }
        }
        return null;
    }


    private static int getFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }


    /**
     * A valve, created by name by {@link MBeanFactory#createValve(String, String)}, with an effect that a client
     * can see.
     */
    public static class HeaderValve extends ValveBase {

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            response.setHeader(VALVE_HEADER, "true");
            getNext().invoke(request, response);
        }
    }
}
