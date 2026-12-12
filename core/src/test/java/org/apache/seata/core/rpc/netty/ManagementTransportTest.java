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
package org.apache.seata.core.rpc.netty;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.JdkSslContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ManagementTransportTest {
    @TempDir
    Path directory;

    @Test
    void requireClientCertificateOnTheManagementListener() throws Exception {
        String password = "temporary-store";
        Path storeFile = directory.resolve("peer.p12");
        Path keytool = Paths.get(System.getProperty("java.home"), "bin", "keytool");
        Process generate = new ProcessBuilder(
                        keytool.toString(),
                        "-genkeypair",
                        "-keyalg",
                        "RSA",
                        "-alias",
                        "peer",
                        "-dname",
                        "CN=localhost",
                        "-keystore",
                        storeFile.toString(),
                        "-storetype",
                        "PKCS12",
                        "-storepass",
                        password,
                        "-keypass",
                        password,
                        "-validity",
                        "1",
                        "-noprompt")
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("keytool.log").toFile())
                .start();
        try {
            assertTrue(generate.waitFor(45, TimeUnit.SECONDS));
            assertEquals(0, generate.exitValue());
        } finally {
            generate.destroyForcibly();
        }

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(storeFile)) {
            store.load(in, password.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password.toCharArray());
        TrustManagerFactory trusts = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trusts.init(store);
        SSLContext mutual = SSLContext.getInstance("TLSv1.2");
        mutual.init(keys.getKeyManagers(), trusts.getTrustManagers(), null);
        SSLContext anonymous = SSLContext.getInstance("TLSv1.2");
        anonymous.init(new javax.net.ssl.KeyManager[0], trusts.getTrustManagers(), null);

        JdkSslContext tls = new JdkSslContext(mutual, false, ClientAuth.REQUIRE);
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            Channel listener = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast(
                                            NettyServerBootstrap.managementProtocolHandler(tls, new ChannelHandler[0]));
                        }
                    })
                    .bind(InetAddress.getLoopbackAddress(), 0)
                    .sync()
                    .channel();
            InetSocketAddress address = (InetSocketAddress) listener.localAddress();
            try (SSLSocket client =
                    (SSLSocket) mutual.getSocketFactory().createSocket(address.getAddress(), address.getPort())) {
                client.setSoTimeout(5000);
                client.startHandshake();
                assertNotNull(client.getSession().getLocalCertificates());
                assertNotNull(client.getSession().getPeerCertificates());
            }
            try (SSLSocket client =
                    (SSLSocket) anonymous.getSocketFactory().createSocket(address.getAddress(), address.getPort())) {
                client.setSoTimeout(5000);
                assertThrows(java.io.IOException.class, client::startHandshake);
            }
            try (Socket plain = new Socket(address.getAddress(), address.getPort())) {
                plain.setSoTimeout(5000);
                plain.getOutputStream()
                        .write("GET /health HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                assertEquals(-1, plain.getInputStream().read());
            }
            listener.close().sync();
        } finally {
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }
}
