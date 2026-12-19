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

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.apache.felix.http.base.internal.logger.SystemLogger;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.util.InetAddressSet;

/**
 * Lets the forwarding headers of a request count only when it comes from a
 * trusted proxy, then hands it to the customizer that reads them (Jetty's
 * {@code ForwardedRequestCustomizer}).
 * <p>
 * A request whose connection does not come from a trusted address loses
 * every forwarding header ({@code Forwarded}, {@code X-Forwarded-*},
 * {@code X-Proxied-Https}, {@code Proxy-auth-cert}, {@code Proxy-ssl-id})
 * before anything reads it, so neither the server nor a script can be told
 * another client address, scheme or host by the client itself.
 * <p>
 * From a trusted proxy, the client is found by reading
 * {@code X-Forwarded-For} (or the {@code for=} of {@code Forwarded}) from the
 * right, skipping the addresses of trusted proxies: the first one that is not
 * trusted is the client. Jetty alone takes the left-most value, which is
 * whatever the client sent when the proxy appends to the header (nginx's
 * {@code $proxy_add_x_forwarded_for}). Of {@code X-Forwarded-Proto},
 * {@code -Host}, {@code -Port} and {@code -Server} the right-most value is
 * kept, the one the nearest proxy wrote.
 * <p>
 * The trusted addresses are the property {@value #TRUSTED_PROXIES}: addresses
 * and CIDR ranges separated by commas or spaces. When it is not set, the
 * loopback and private networks are trusted ({@value #DEFAULT_TRUSTED}). Set
 * to an empty value, no one is trusted and the headers never count.
 */
public class TrustedProxyCustomizer implements HttpConfiguration.Customizer
{
    public static final String TRUSTED_PROXIES = "org.mintjams.http.proxy.trusted";

    public static final String DEFAULT_TRUSTED = "127.0.0.0/8, ::1, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16, fc00::/7";

    private static final String FORWARDED = "Forwarded";
    private static final String X_FORWARDED_FOR = "X-Forwarded-For";
    private static final String[] RIGHT_MOST = { "X-Forwarded-Proto", "X-Forwarded-Host", "X-Forwarded-Port", "X-Forwarded-Server" };
    private static final String[] OTHER_FORWARDING = { "X-Proxied-Https", "Proxy-auth-cert", "Proxy-ssl-id" };

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    private final HttpConfiguration.Customizer delegate;
    private final InetAddressSet trusted = new InetAddressSet();
    private final String description;

    public TrustedProxyCustomizer(HttpConfiguration.Customizer delegate, String trustedProxies)
    {
        this.delegate = delegate;
        String list = (trustedProxies == null) ? DEFAULT_TRUSTED : trustedProxies;
        List<String> taken = new ArrayList<>();
        for (String entry : list.split("[,\\s]+"))
        {
            if (entry.isEmpty())
            {
                continue;
            }
            try
            {
                this.trusted.add(entry);
                taken.add(entry);
            }
            catch (RuntimeException ex)
            {
                SystemLogger.LOGGER.warn("{}: {} is not an address or a CIDR range, left out.", TRUSTED_PROXIES, entry);
            }
        }
        this.description = taken.isEmpty() ? "none" : String.join(", ", taken);
        SystemLogger.LOGGER.info("Forwarding headers are taken from trusted proxies only: {}", this.description);
    }

    @Override
    public Request customize(Request request, HttpFields.Mutable responseHeaders)
    {
        // Jetty 12: the request is immutable; changed headers are passed on in
        // a Request.Wrapper, which the delegate (and everything after it) sees.
        HttpFields fields = request.getHeaders();
        if (!hasForwarding(fields))
        {
            return this.delegate.customize(request, responseHeaders);
        }

        HttpFields.Mutable kept = HttpFields.build(fields);
        if (!isTrusted(peerOf(request)))
        {
            removeForwarding(kept);
            return withHeaders(request, kept.asImmutable());
        }

        keepClient(kept);
        for (String name : RIGHT_MOST)
        {
            keepRightMost(kept, name);
        }
        return this.delegate.customize(withHeaders(request, kept.asImmutable()), responseHeaders);
    }

    private static Request withHeaders(Request request, HttpFields headers)
    {
        return new Request.Wrapper(request)
        {
            @Override
            public HttpFields getHeaders()
            {
                return headers;
            }
        };
    }

    @Override
    public String toString()
    {
        return getClass().getSimpleName() + "[trusted=" + this.description + "]";
    }

    private static boolean hasForwarding(HttpFields fields)
    {
        for (HttpField field : fields)
        {
            if (isForwarding(field.getName()))
            {
                return true;
            }
        }
        return false;
    }

    private static boolean isForwarding(String name)
    {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.equals("forwarded") || n.startsWith("x-forwarded-"))
        {
            return true;
        }
        for (String other : OTHER_FORWARDING)
        {
            if (n.equals(other.toLowerCase(Locale.ROOT)))
            {
                return true;
            }
        }
        return false;
    }

    private static void removeForwarding(HttpFields.Mutable fields)
    {
        List<String> names = new ArrayList<>();
        for (HttpField field : fields)
        {
            if (isForwarding(field.getName()) && !names.contains(field.getName()))
            {
                names.add(field.getName());
            }
        }
        for (String name : names)
        {
            fields.remove(name);
        }
    }

    private static InetAddress peerOf(Request request)
    {
        SocketAddress address = request.getConnectionMetaData().getRemoteSocketAddress();
        if (address instanceof InetSocketAddress)
        {
            return ((InetSocketAddress) address).getAddress();
        }
        return null;
    }

    private boolean isTrusted(InetAddress address)
    {
        return address != null && this.trusted.test(address);
    }

    /**
     * Leaves in {@code X-Forwarded-For} and {@code Forwarded} only the hop of
     * the client: read from the right, the first address that is not a
     * trusted proxy (the left-most when all are). A value that is not an
     * address ({@code unknown}, an obfuscated name) ends the search: the header
     * is removed and the request keeps the proxy's address.
     */
    private void keepClient(HttpFields.Mutable fields)
    {
        List<String> values = valuesOf(fields, X_FORWARDED_FOR);
        if (!values.isEmpty())
        {
            String client = pick(values, values);
            fields.remove(X_FORWARDED_FOR);
            if (client != null)
            {
                fields.put(X_FORWARDED_FOR, client);
            }
        }

        List<String> elements = valuesOf(fields, FORWARDED);
        if (!elements.isEmpty())
        {
            List<String> fors = new ArrayList<>();
            for (String element : elements)
            {
                fors.add(forOf(element));
            }
            String chosen = pick(fors, elements);
            fields.remove(FORWARDED);
            if (chosen != null)
            {
                fields.put(FORWARDED, chosen);
            }
        }
    }

    /** {@code results.get(i)} for the hop {@code addresses.get(i)} that is the client, or null. */
    private String pick(List<String> addresses, List<String> results)
    {
        for (int i = addresses.size() - 1; i >= 0; i--)
        {
            InetAddress address = parse(addresses.get(i));
            if (address == null)
            {
                return null;
            }
            if (!isTrusted(address) || i == 0)
            {
                return results.get(i);
            }
        }
        return null;
    }

    private static void keepRightMost(HttpFields.Mutable fields, String name)
    {
        List<String> values = valuesOf(fields, name);
        if (values.size() > 1)
        {
            fields.remove(name);
            fields.put(name, values.get(values.size() - 1));
        }
    }

    /** The comma-separated values of every field of that name, in order; commas inside quotes stay. */
    private static List<String> valuesOf(HttpFields fields, String name)
    {
        List<String> values = new ArrayList<>();
        for (HttpField field : fields)
        {
            if (!field.getName().equalsIgnoreCase(name) || field.getValue() == null)
            {
                continue;
            }
            String value = field.getValue();
            StringBuilder current = new StringBuilder();
            boolean quoted = false;
            for (int i = 0; i < value.length(); i++)
            {
                char c = value.charAt(i);
                if (c == '"')
                {
                    quoted = !quoted;
                }
                if (c == ',' && !quoted)
                {
                    add(values, current);
                    current.setLength(0);
                }
                else
                {
                    current.append(c);
                }
            }
            add(values, current);
        }
        return values;
    }

    private static void add(List<String> values, StringBuilder value)
    {
        String v = value.toString().trim();
        if (!v.isEmpty())
        {
            values.add(v);
        }
    }

    /** The {@code for=} of a {@code Forwarded} element, or "" when it has none. */
    private static String forOf(String element)
    {
        for (String pair : element.split(";"))
        {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).trim().equalsIgnoreCase("for"))
            {
                return pair.substring(eq + 1).trim();
            }
        }
        return "";
    }

    /**
     * The address of a hop: an IPv4 or IPv6 literal, with or without quotes,
     * brackets and a port. Null for anything else; names are never looked up.
     */
    static InetAddress parse(String hop)
    {
        String s = hop.trim();
        if (s.length() > 1 && s.startsWith("\"") && s.endsWith("\""))
        {
            s = s.substring(1, s.length() - 1).trim();
        }
        if (s.startsWith("["))
        {
            int end = s.indexOf(']');
            if (end < 0)
            {
                return null;
            }
            s = s.substring(1, end);
        }
        else if (s.indexOf(':') >= 0 && s.indexOf(':') == s.lastIndexOf(':'))
        {
            // IPv4 with a port.
            s = s.substring(0, s.indexOf(':'));
        }
        if (!IPV4.matcher(s).matches() && !IPV6.matcher(s).matches())
        {
            return null;
        }
        try
        {
            return InetAddress.getByName(s);
        }
        catch (Exception ex)
        {
            return null;
        }
    }
}
