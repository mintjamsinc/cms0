/*
 * Copyright (c) 2022 MintJams Inc.
 * 
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 * 
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 * 
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.mintjams.script.eip;

import java.util.Map;
import java.util.Map.Entry;

import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.ExchangePropertyKey;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.support.DefaultExchange;
import org.mintjams.rt.cms.internal.CmsService;
import org.mintjams.rt.cms.internal.script.WorkspaceScriptContext;
import org.mintjams.tools.adapter.Adaptable;
import org.mintjams.tools.adapter.Adaptables;

public class Reply implements Adaptable {

	private final MessageSender fMessageSender;
	private final Object fBody;
	private final Map<String, Object> fHeaders;
	private final Map<String, Object> fProperties;

	protected Reply(MessageSender messageSender) throws Exception {
		fMessageSender = messageSender;
		CamelContext camelContext = getCamelContext(fMessageSender);
		Exchange exchange = createExchange(camelContext, fMessageSender);
		exchange.setPattern(ExchangePattern.InOut);
		Exchange reply = getProducerTemplate(fMessageSender).send(fMessageSender.getEndpointURI(), exchange);
		// ProducerTemplate.send() does not throw: a failure is left on the
		// returned exchange. Throw it, so that a route that failed, or a direct:
		// endpoint nothing consumes, is not answered as a success.
		Exception failure = reply.getException();
		if (failure != null) {
			throw failure;
		}
		fBody = reply.getMessage().getBody();
		fHeaders = reply.getMessage().getHeaders();
		fProperties = reply.getProperties();
	}

	/**
	 * Send a message asynchronously (fire-and-forget).
	 * The Camel route runs in a separate thread; this method returns immediately.
	 */
	static void sendAsync(MessageSender messageSender) throws Exception {
		CamelContext camelContext = getCamelContext(messageSender);
		Exchange exchange = createExchange(camelContext, messageSender);
		exchange.setPattern(ExchangePattern.InOnly);
		String endpointURI = messageSender.getEndpointURI();
		// Nobody waits for the outcome, so a failure is logged here unless it
		// was already reported: a route's error handler logs what it gave up on
		// and leaves the failed route's id on the exchange (its exhausted flag
		// is cleared on the way out, so it cannot tell), while a direct:
		// endpoint that no route consumes fails before any route, and nothing
		// logs it.
		getProducerTemplate(messageSender).asyncSend(endpointURI, exchange).whenComplete((sent, error) -> {
			Throwable failure = (error != null) ? error : ((sent != null) ? sent.getException() : null);
			if (failure == null) {
				return;
			}
			if (error == null && sent.getProperty(ExchangePropertyKey.FAILURE_ROUTE_ID) != null) {
				return;
			}
			CmsService.getLogger(Reply.class).warn("Could not send to " + endpointURI + ": " + failure.getMessage());
		});
	}

	private static CamelContext getCamelContext(MessageSender messageSender) throws Exception {
		WorkspaceScriptContext context = Adaptables.getAdapter(messageSender, WorkspaceScriptContext.class);
		return CmsService
				.getWorkspaceIntegrationEngineProvider(context.getWorkspaceName())
				.getCamelContext();
	}

	private static ProducerTemplate getProducerTemplate(MessageSender messageSender) throws Exception {
		WorkspaceScriptContext context = Adaptables.getAdapter(messageSender, WorkspaceScriptContext.class);
		return CmsService
				.getWorkspaceIntegrationEngineProvider(context.getWorkspaceName())
				.getProducerTemplate();
	}

	private static Exchange createExchange(CamelContext camelContext, MessageSender messageSender) {
		Exchange exchange = new DefaultExchange(camelContext);
		exchange.getIn().setBody(messageSender.getBody());
		if (messageSender.getHeaders() != null) {
			for (Entry<String, Object> e : messageSender.getHeaders().entrySet()) {
				exchange.getIn().setHeader(e.getKey(), e.getValue());
			}
		}
		if (messageSender.getProperties() != null) {
			for (Entry<String, Object> e : messageSender.getProperties().entrySet()) {
				exchange.setProperty(e.getKey(), e.getValue());
			}
		}
		return exchange;
	}

	public Object getBody() {
		return fBody;
	}

	public Object getHeader(String name) {
		return fHeaders.get(name);
	}

	public Map<String, Object> getHeaders() {
		return fHeaders;
	}

	public Object getProperty(String name) {
		return fProperties.get(name);
	}

	public Map<String, Object> getProperties() {
		return fProperties;
	}

	@Override
	public <AdapterType> AdapterType adaptTo(Class<AdapterType> adapterType) {
		return Adaptables.getAdapter(fMessageSender, adapterType);
	}

}
