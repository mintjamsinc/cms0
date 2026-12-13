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
package org.apache.felix.http.jetty.internal;

import org.apache.felix.http.jetty.LoadBalancerCustomizerFactory;
import org.eclipse.jetty.server.ForwardedRequestCustomizer;
import org.eclipse.jetty.server.HttpConfiguration;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;

/**
 * The customizer behind {@code org.apache.felix.proxy.load.balancer.connection.enable}.
 * <p>
 * Upstream this returns Jetty's {@link ForwardedRequestCustomizer} as it is,
 * which takes the forwarding headers of every request, from whoever sent
 * them. Here it is wrapped in a {@link TrustedProxyCustomizer}: the headers
 * count only on a connection from a trusted proxy, listed in the framework
 * (or system) property {@value TrustedProxyCustomizer#TRUSTED_PROXIES}.
 */
public class ForwardedRequestCustomizerFactory implements LoadBalancerCustomizerFactory
{
    @Override
    public HttpConfiguration.Customizer createCustomizer()
    {
        String trusted = null;
        Bundle bundle = FrameworkUtil.getBundle(ForwardedRequestCustomizerFactory.class);
        BundleContext context = (bundle == null) ? null : bundle.getBundleContext();
        if (context != null)
        {
            trusted = context.getProperty(TrustedProxyCustomizer.TRUSTED_PROXIES);
        }
        if (trusted == null)
        {
            trusted = System.getProperty(TrustedProxyCustomizer.TRUSTED_PROXIES);
        }
        return new TrustedProxyCustomizer(new ForwardedRequestCustomizer(), trusted);
    }
}
