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

package org.mintjams.script.bpm;

import java.util.HashMap;
import java.util.Map;

import org.operaton.bpm.engine.RuntimeService;
import org.operaton.bpm.engine.runtime.Execution;
import org.operaton.bpm.engine.runtime.MessageCorrelationBuilder;
import org.operaton.bpm.engine.runtime.MessageCorrelationResult;
import org.operaton.bpm.engine.runtime.ExecutionQuery;
import org.mintjams.tools.lang.Strings;

public class MessageCorrelator {

	private final ProcessAPI fProcessAPI;
	private String fProcessDefinitionId;
	private String fProcessDefinitionKey;
	private String fProcessInstanceId;
	private String fMessageName;
	private String fBusinessKey;
	private Map<String, Object> fCorrelationKeys;
	private Map<String, Object> fVariables;
	private String fUserId;
	private String fComment;

	protected MessageCorrelator(ProcessAPI processAPI) {
		fProcessAPI = processAPI;
	}

	public MessageCorrelator setProcessDefinitionId(String processDefinitionId) {
		fProcessDefinitionId = processDefinitionId;
		return this;
	}

	public MessageCorrelator setProcessDefinitionKey(String processDefinitionKey) {
		fProcessDefinitionKey = processDefinitionKey;
		return this;
	}

	public MessageCorrelator setProcessInstanceId(String processInstanceId) {
		fProcessInstanceId = processInstanceId;
		return this;
	}

	public MessageCorrelator setMessageName(String messageName) {
		fMessageName = messageName;
		return this;
	}

	public MessageCorrelator setBusinessKey(String businessKey) {
		fBusinessKey = businessKey;
		return this;
	}

	public MessageCorrelator setCorrelationKeys(Map<String, Object> keys) {
		if (keys == null) {
			fCorrelationKeys = null;
			return this;
		}

		if (fCorrelationKeys == null) {
			fCorrelationKeys = new HashMap<>();
		}
		fCorrelationKeys.putAll(keys);
		return this;
	}

	public MessageCorrelator setCorrelationKey(String keyName, Object value) {
		if (Strings.isEmpty(keyName)) {
			throw new IllegalArgumentException("Key name must not be null or empty.");
		}

		if (fCorrelationKeys == null) {
			fCorrelationKeys = new HashMap<>();
		}
		fCorrelationKeys.put(keyName, value);
		return this;
	}

	public MessageCorrelator setVariables(Map<String, Object> variables) {
		if (variables == null) {
			fVariables = null;
			return this;
		}

		if (fVariables == null) {
			fVariables = new HashMap<>();
		}
		fVariables.putAll(variables);
		return this;
	}

	public MessageCorrelator setVariable(String variableName, Object value) {
		if (Strings.isEmpty(variableName)) {
			throw new IllegalArgumentException("Variable name must not be null or empty.");
		}

		if (fVariables == null) {
			fVariables = new HashMap<>();
		}
		fVariables.put(variableName, value);
		return this;
	}

	public MessageCorrelator setUserId(String userId) {
		fUserId = userId;
		return this;
	}

	/**
	 * A comment on the process the message reaches, written by the user who
	 * tells it (the note given when publishing, say): kept with the process,
	 * not as a variable, and shown in its history after the step the message
	 * triggered. Written in the same transaction as the correlation, so it
	 * also belongs to a process the message ends; blank, or at history level
	 * {@code none}, none is written.
	 */
	public MessageCorrelator setComment(String comment) {
		fComment = comment;
		return this;
	}

	public void correlate() {
		if (Strings.isEmpty(fMessageName)) {
			throw new IllegalStateException("The message name must not be empty");
		}

		fProcessAPI.callAsUser(fUserId, () -> fProcessAPI.inOneCommand(() -> {
			String processInstanceId = correlateMessage();
			if (processInstanceId != null) {
				fProcessAPI.writeComment(null, processInstanceId, fComment);
			}
			return null;
		}));
	}

	/** Correlates the message; answers the process instance it reached (null when the engine does not say). */
	private String correlateMessage() {
		RuntimeService runtime = fProcessAPI.getEngine().getRuntimeService();

		if (!Strings.isEmpty(fProcessInstanceId)) {
			ExecutionQuery query = runtime.createExecutionQuery()
					.processInstanceId(fProcessInstanceId)
					.messageEventSubscriptionName(fMessageName);
			if (!Strings.isEmpty(fProcessDefinitionKey)) {
				query.processDefinitionKey(fProcessDefinitionKey);
			}
			if (!Strings.isEmpty(fProcessDefinitionId)) {
				query.processDefinitionId(fProcessDefinitionId);
			}
			if (!Strings.isEmpty(fBusinessKey)) {
				query.processInstanceBusinessKey(fBusinessKey);
			}
			Execution execution = query.singleResult();
			if (execution == null) {
				throw new IllegalStateException("Could not find waiting process instance with id '" + fProcessInstanceId + "' for message '" + fMessageName + "'");
			}

			runtime.messageEventReceived(fMessageName, execution.getId(), fVariables);
			return execution.getProcessInstanceId();
		}

		// The engine refuses a null map of correlation keys ("variables is
		// null"); none set means none required.
		Map<String, Object> correlationKeys = (fCorrelationKeys != null) ? fCorrelationKeys : new HashMap<>();
		Map<String, Object> variables = (fVariables != null) ? fVariables : new HashMap<>();
		// The same as RuntimeService.correlateMessage, answering where it went.
		MessageCorrelationBuilder correlation = runtime.createMessageCorrelation(fMessageName)
				.processInstanceVariablesEqual(correlationKeys)
				.setVariables(variables);
		if (!Strings.isEmpty(fBusinessKey)) {
			correlation.processInstanceBusinessKey(fBusinessKey);
		}
		MessageCorrelationResult result = correlation.correlateWithResult();
		if (result.getExecution() != null) {
			return result.getExecution().getProcessInstanceId();
		}
		return (result.getProcessInstance() != null) ? result.getProcessInstance().getId() : null;
	}

}
