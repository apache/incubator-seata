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
package org.apache.seata.core.rpc;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import io.netty.util.DefaultAttributeMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public final class ChannelTestUtils {

    private ChannelTestUtils() {}

    public static Channel mockChannelWithAttributes() {
        Channel channel = mock(Channel.class);
        DefaultAttributeMap attributes = new DefaultAttributeMap();
        when(channel.attr(any()))
                .thenAnswer(invocation -> attributes.attr(invocation.<AttributeKey<Object>>getArgument(0)));
        when(channel.hasAttr(any()))
                .thenAnswer(invocation -> attributes.hasAttr(invocation.<AttributeKey<Object>>getArgument(0)));
        return channel;
    }
}
