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

import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.ssl.SslHandler;
import org.apache.seata.common.util.ManagementTls;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;

final class ManagementHttpAccess {
    private ManagementHttpAccess() {}

    static boolean permits(ChannelHandlerContext ctx, HttpMethod method, String path) {
        if (!ManagementTls.enabled()) {
            return true;
        }
        Channel channel = ctx.channel();
        SslHandler tls = channel.pipeline().get(SslHandler.class);
        if (tls == null && channel.parent() != null) {
            tls = channel.parent().pipeline().get(SslHandler.class);
        }
        if (tls == null || !tls.handshakeFuture().isSuccess() || !tls.engine().getNeedClientAuth()) {
            return false;
        }
        if (isDiscoveryRequest(method, path)) {
            return true;
        }
        try {
            byte[] certificate =
                    tls.engine().getSession().getPeerCertificates()[0].getEncoded();
            String fingerprint =
                    ByteBufUtil.hexDump(MessageDigest.getInstance("SHA-256").digest(certificate));
            return ManagementTls.current().isAdministrator(fingerprint);
        } catch (SSLPeerUnverifiedException | CertificateEncodingException e) {
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean isDiscoveryRequest(HttpMethod method, String path) {
        return HttpMethod.GET.equals(method) && ("/metadata/v1/cluster".equals(path) || "/health".equals(path))
                || HttpMethod.POST.equals(method) && "/metadata/v1/watch".equals(path);
    }
}
