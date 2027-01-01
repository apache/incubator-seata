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
package org.apache.seata.core.rpc.netty.http;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.ssl.SslHandler;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.apache.seata.common.util.ManagementTls;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagementHttpAccessTest {
    @Test
    void dispatchersRequireAnAuthenticatedChannelWhenEnabled() {
        EmbeddedChannel http1 = new EmbeddedChannel(new HttpDispatchHandler());
        EmbeddedChannel http2 = new EmbeddedChannel(new Http2HttpHandler());
        try (MockedStatic<ManagementTls> mode = mockStatic(ManagementTls.class)) {
            mode.when(ManagementTls::enabled).thenReturn(true);
            http1.writeInbound(new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/health"));
            FullHttpResponse first = http1.readOutbound();
            try {
                assertEquals(403, first.status().code());
            } finally {
                first.release();
            }
            http2.writeInbound(new DefaultHttp2HeadersFrame(
                    new DefaultHttp2Headers().method("GET").path("/health"), true));
            Http2HeadersFrame second = http2.readOutbound();
            assertEquals("403", second.headers().status().toString());
        } finally {
            http1.finishAndReleaseAll();
            http2.finishAndReleaseAll();
        }
    }

    @Test
    void checksTheAuthenticatedConnectionForEachStream() throws Exception {
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        Channel stream = mock(Channel.class);
        Channel socket = mock(Channel.class);
        ChannelPipeline streamPipeline = mock(ChannelPipeline.class);
        ChannelPipeline socketPipeline = mock(ChannelPipeline.class);
        when(ctx.channel()).thenReturn(stream);
        when(stream.pipeline()).thenReturn(streamPipeline);
        when(stream.parent()).thenReturn(socket);
        when(socket.pipeline()).thenReturn(socketPipeline);
        SslHandler ssl = mock(SslHandler.class);
        SSLEngine engine = mock(SSLEngine.class);
        SSLSession session = mock(SSLSession.class);
        X509Certificate peer = mock(X509Certificate.class);
        when(peer.getEncoded()).thenReturn(new byte[0]);
        when(ssl.engine()).thenReturn(engine);
        when(engine.getSession()).thenReturn(session);
        when(session.getPeerCertificates()).thenReturn(new Certificate[] {peer});
        ManagementTls settings = mock(ManagementTls.class);
        try (MockedStatic<ManagementTls> mode = mockStatic(ManagementTls.class)) {
            assertTrue(ManagementHttpAccess.permits(ctx, HttpMethod.POST, "/vgroup/v1/add"));
            mode.when(ManagementTls::enabled).thenReturn(true);
            mode.when(ManagementTls::current).thenReturn(settings);
            assertFalse(ManagementHttpAccess.permits(ctx, HttpMethod.GET, "/health"));
            when(socketPipeline.get(SslHandler.class)).thenReturn(ssl);
            doReturn(ImmediateEventExecutor.INSTANCE.newSucceededFuture(socket))
                    .when(ssl)
                    .handshakeFuture();
            assertFalse(ManagementHttpAccess.permits(ctx, HttpMethod.GET, "/health"));
            when(engine.getNeedClientAuth()).thenReturn(true);
            assertTrue(ManagementHttpAccess.permits(ctx, HttpMethod.GET, "/health"));
            assertFalse(ManagementHttpAccess.permits(ctx, HttpMethod.POST, "/vgroup/v1/add"));
            when(settings.isAdministrator("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
                    .thenReturn(true);
            assertTrue(ManagementHttpAccess.permits(ctx, HttpMethod.POST, "/vgroup/v1/add"));
            when(session.getPeerCertificates()).thenThrow(new SSLPeerUnverifiedException("missing peer"));
            assertFalse(ManagementHttpAccess.permits(ctx, HttpMethod.POST, "/vgroup/v1/add"));
        }
    }

    @Test
    void discoveryCertificatesHaveNarrowRoutePermissions() {
        assertTrue(ManagementHttpAccess.isDiscoveryRequest(HttpMethod.GET, "/metadata/v1/cluster"));
        assertTrue(ManagementHttpAccess.isDiscoveryRequest(HttpMethod.POST, "/metadata/v1/watch"));
        assertTrue(ManagementHttpAccess.isDiscoveryRequest(HttpMethod.GET, "/health"));
        assertFalse(ManagementHttpAccess.isDiscoveryRequest(HttpMethod.PUT, "/metadata/v1/cluster"));
        assertFalse(ManagementHttpAccess.isDiscoveryRequest(HttpMethod.POST, "/vgroup/v1/add"));
    }
}
