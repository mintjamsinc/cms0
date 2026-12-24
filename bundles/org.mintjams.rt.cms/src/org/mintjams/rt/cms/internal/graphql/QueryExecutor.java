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

package org.mintjams.rt.cms.internal.graphql;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.jcr.Node;
import javax.jcr.NodeIterator;
import javax.jcr.Property;
import javax.jcr.PropertyIterator;
import javax.jcr.Session;
import javax.jcr.query.Query;
import javax.jcr.query.QueryManager;
import javax.jcr.query.QueryResult;
import javax.jcr.query.Row;
import javax.jcr.query.RowIterator;
import javax.jcr.security.AccessControlEntry;
import javax.jcr.security.AccessControlList;
import javax.jcr.security.AccessControlManager;
import javax.jcr.security.AccessControlPolicy;
import javax.jcr.security.Privilege;
import javax.jcr.version.Version;
import javax.jcr.version.VersionHistory;
import javax.jcr.version.VersionIterator;
import javax.jcr.version.VersionManager;

import org.mintjams.jcr.util.JCRs;
import org.mintjams.rt.cms.internal.graphql.ast.Field;
import org.mintjams.rt.cms.internal.graphql.ast.GraphQLParser;
import org.mintjams.rt.cms.internal.graphql.ast.Operation;
import org.mintjams.rt.cms.internal.graphql.ast.SelectionSet;
import org.mintjams.tools.lang.Strings;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.mintjams.rt.cms.internal.graphql.type.NodeMapper;
import org.mintjams.rt.cms.internal.graphql.type.PrincipalDisplayNameResolver;
import org.mintjams.rt.cms.internal.util.ISO8601;

/**
 * Class for executing GraphQL Query operations with advanced parsing and field selection optimization
 */
public class QueryExecutor {

	private final Session session;
	private final GraphQLParser parser;
	private final PrincipalDisplayNameResolver principalResolver;

	// Query patterns (simple implementation)
	private static final Pattern NODE_QUERY_PATTERN = Pattern
			.compile("node\\s*\\(\\s*path\\s*:\\s*\"([^\"]+)\"\\s*\\)");
	private static final Pattern CHILDREN_QUERY_PATTERN = Pattern.compile(
			"children\\s*\\(\\s*path\\s*:\\s*\"([^\"]+)\"(?:\\s*,\\s*first\\s*:\\s*(\\d+))?(?:\\s*,\\s*after\\s*:\\s*\"([^\"]+)\")?\\s*\\)");
	private static final Pattern REFERENCES_QUERY_PATTERN = Pattern.compile(
			"references\\s*\\(\\s*path\\s*:\\s*\"([^\"]+)\"(?:\\s*,\\s*first\\s*:\\s*(\\d+))?(?:\\s*,\\s*after\\s*:\\s*\"([^\"]+)\")?\\s*\\)");

	public QueryExecutor(Session session) {
		this.session = session;
		this.parser = new GraphQLParser();
		this.principalResolver = new PrincipalDisplayNameResolver(session);
	}

	/**
	 * Execute node query with field selection optimization
	 * Example: { node(path: "/content/page1") { name path } }
	 * Also supports variable syntax: query Node($path: String!) { node(path: $path) { name path } }
	 */
	public Map<String, Object> executeNodeQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Parse query to get field selection
		Operation operation = parser.parse(query, variables);
		Field rootField = operation.getRootField();
		SelectionSet nodeSelection = rootField != null ? rootField.getSelectionSet() : null;

		// Extract path - try literal pattern first, then variable pattern
		String path = extractPath(query, NODE_QUERY_PATTERN, variables);

		if (path == null) {
			// Try variable pattern: node(path: $path)
			Pattern varPattern = Pattern.compile("node\\s*\\(\\s*path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher varMatcher = varPattern.matcher(query);
			if (varMatcher.find()) {
				String varName = varMatcher.group(1);
				path = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (path == null) {
			throw new IllegalArgumentException("Invalid node query: path not found " + query);
		}

		Map<String, Object> result = new HashMap<>();
		if (session.nodeExists(path)) {
			Node node = session.getNode(path);
			// Use optimized mapper with field selection
			result.put("node", NodeMapper.toGraphQL(node, nodeSelection, principalResolver));
		} else {
			result.put("node", null);
		}

		return result;
	}

	/**
	 * Execute children query (Relay Connection specification) with field selection optimization
	 * Example: { children(path: "/content", first: 10, after: "cursor") { edges { node { name } cursor } pageInfo { hasNextPage hasPreviousPage startCursor endCursor } totalCount } }
	 * Also supports variable syntax: query ListChildren($path: String!, $first: Int, $after: String) { children(path: $path, first: $first, after: $after) { ... } }
	 */
	public Map<String, Object> executeChildrenQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Parse query to get field selection
		Operation operation = parser.parse(query, variables);
		Field rootField = operation.getRootField();
		SelectionSet childrenSelection = rootField != null ? rootField.getSelectionSet() : null;

		// Extract node selection from edges.node
		SelectionSet nodeSelection = null;
		if (childrenSelection != null && childrenSelection.hasField("edges")) {
			SelectionSet edgesSelection = childrenSelection.getNestedSelectionSet("edges");
			if (edgesSelection != null && edgesSelection.hasField("node")) {
				nodeSelection = edgesSelection.getNestedSelectionSet("node");
			}
		}

		// Extract parameters - try literal pattern first, then variable pattern
		String path = null;
		int first = 20; // default
		String afterCursor = null;

		Matcher matcher = CHILDREN_QUERY_PATTERN.matcher(query);
		if (matcher.find()) {
			// Literal pattern matched
			path = resolveVariable(matcher.group(1), variables);
			first = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 20;
			afterCursor = matcher.group(3) != null ? resolveVariable(matcher.group(3), variables) : null;
		} else {
			// Try variable pattern: children(path: $path, first: $first, after: $after)
			// Extract path variable
			Pattern pathVarPattern = Pattern.compile("children\\s*\\([^)]*path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher pathVarMatcher = pathVarPattern.matcher(query);
			if (pathVarMatcher.find()) {
				String varName = pathVarMatcher.group(1);
				path = variables != null ? (String) variables.get(varName) : null;
			}

			// Extract first variable
			Pattern firstVarPattern = Pattern.compile("children\\s*\\([^)]*first\\s*:\\s*\\$([^\\s,)]+)");
			Matcher firstVarMatcher = firstVarPattern.matcher(query);
			if (firstVarMatcher.find()) {
				String varName = firstVarMatcher.group(1);
				Object varValue = variables != null ? variables.get(varName) : null;
				if (varValue != null) {
					first = varValue instanceof Number ? ((Number) varValue).intValue() : Integer.parseInt(varValue.toString());
				}
			}

			// Extract after variable
			Pattern afterVarPattern = Pattern.compile("children\\s*\\([^)]*after\\s*:\\s*\\$([^\\s,)]+)");
			Matcher afterVarMatcher = afterVarPattern.matcher(query);
			if (afterVarMatcher.find()) {
				String varName = afterVarMatcher.group(1);
				afterCursor = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (path == null) {
			throw new IllegalArgumentException("Invalid children query: path not found " + query);
		}

		if (!session.nodeExists(path)) {
			throw new IllegalArgumentException("Node not found: " + path);
		}

		Node parentNode = session.getNode(path);
		NodeIterator iterator = parentNode.getNodes();

		// Counted only when the selection asks for it — a page request that
		// omits totalCount costs no COUNT statement.
		boolean includeTotalCount = (childrenSelection == null) || childrenSelection.hasField("totalCount");
		long totalCount = -1;
		if (includeTotalCount) {
			totalCount = iterator.getSize();

			// If totalCount is unknown, count manually
			if (totalCount == -1) {
				totalCount = 0;
				while (iterator.hasNext()) {
					iterator.nextNode();
					totalCount++;
				}
				// Re-get iterator
				iterator = parentNode.getNodes();
			}
		}

		// Decode cursor to get starting position
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		// Skip to start position
		if (startPosition > 0) {
			iterator.skip(startPosition);
		}

		// Build edges with cursors (using optimized field selection)
		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		int count = 0;

		while (iterator.hasNext() && count < first) {
			Node child = iterator.nextNode();

			Map<String, Object> edge = new HashMap<>();
			// Use optimized mapper with field selection
			edge.put("node", NodeMapper.toGraphQL(child, nodeSelection, principalResolver));
			edge.put("cursor", encodeCursor(currentPosition));

			edges.add(edge);
			currentPosition++;
			count++;
		}

		// Build pageInfo
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", iterator.hasNext());
		pageInfo.put("hasPreviousPage", startPosition > 0);

		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		// Build connection
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		if (includeTotalCount) {
			connection.put("totalCount", totalCount);
		}

		Map<String, Object> result = new HashMap<>();
		result.put("children", connection);

		return result;
	}

	/**
	 * Encode position to Base64 cursor
	 */
	private String encodeCursor(int position) {
		String cursorString = "arrayconnection:" + position;
		return Base64.getEncoder().encodeToString(cursorString.getBytes());
	}

	/**
	 * Decode Base64 cursor to position
	 */
	private int decodeCursor(String cursor) {
		try {
			String decoded = new String(Base64.getDecoder().decode(cursor));
			if (decoded.startsWith("arrayconnection:")) {
				return Integer.parseInt(decoded.substring("arrayconnection:".length()));
			}
			return 0;
		} catch (Throwable ex) {
			return 0;
		}
	}

	/**
	 * Execute references query with Relay Connection format and pagination
	 * Returns nodes that reference the specified node in Connection format
	 * Example: { references(path: "/content/target", first: 10, after: "cursor") { edges { node { path name } cursor } pageInfo { hasNextPage } totalCount } }
	 * Also supports variable syntax: query ListReferences($path: String!, $first: Int, $after: String) { references(path: $path, first: $first, after: $after) { ... } }
	 */
	public Map<String, Object> executeReferencesQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Parse query to get field selection
		Operation operation = parser.parse(query, variables);
		Field rootField = operation.getRootField();
		SelectionSet referencesSelection = rootField != null ? rootField.getSelectionSet() : null;

		// Extract node selection from edges.node
		SelectionSet nodeSelection = null;
		if (referencesSelection != null && referencesSelection.hasField("edges")) {
			SelectionSet edgesSelection = referencesSelection.getNestedSelectionSet("edges");
			if (edgesSelection != null && edgesSelection.hasField("node")) {
				nodeSelection = edgesSelection.getNestedSelectionSet("node");
			}
		}

		// Extract parameters - try literal pattern first, then variable pattern
		String path = null;
		int first = 20; // default
		String afterCursor = null;

		Matcher matcher = REFERENCES_QUERY_PATTERN.matcher(query);
		if (matcher.find()) {
			// Literal pattern matched
			path = resolveVariable(matcher.group(1), variables);
			first = matcher.group(2) != null ? Integer.parseInt(matcher.group(2)) : 20;
			afterCursor = matcher.group(3) != null ? resolveVariable(matcher.group(3), variables) : null;
		} else {
			// Try variable pattern: references(path: $path, first: $first, after: $after)
			// Extract path variable
			Pattern pathVarPattern = Pattern.compile("references\\s*\\([^)]*path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher pathVarMatcher = pathVarPattern.matcher(query);
			if (pathVarMatcher.find()) {
				String varName = pathVarMatcher.group(1);
				path = variables != null ? (String) variables.get(varName) : null;
			}

			// Extract first variable
			Pattern firstVarPattern = Pattern.compile("references\\s*\\([^)]*first\\s*:\\s*\\$([^\\s,)]+)");
			Matcher firstVarMatcher = firstVarPattern.matcher(query);
			if (firstVarMatcher.find()) {
				String varName = firstVarMatcher.group(1);
				Object varValue = variables != null ? variables.get(varName) : null;
				if (varValue != null) {
					first = varValue instanceof Number ? ((Number) varValue).intValue() : Integer.parseInt(varValue.toString());
				}
			}

			// Extract after variable
			Pattern afterVarPattern = Pattern.compile("references\\s*\\([^)]*after\\s*:\\s*\\$([^\\s,)]+)");
			Matcher afterVarMatcher = afterVarPattern.matcher(query);
			if (afterVarMatcher.find()) {
				String varName = afterVarMatcher.group(1);
				afterCursor = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (path == null) {
			throw new IllegalArgumentException("Invalid references query: path not found " + query);
		}

		if (!session.nodeExists(path)) {
			throw new IllegalArgumentException("Node not found: " + path);
		}

		Node targetNode = session.getNode(path);

		// Get UUID if node is referenceable
		if (!targetNode.isNodeType("mix:referenceable")) {
			// If not referenceable, return empty connection
			Map<String, Object> pageInfo = new HashMap<>();
			pageInfo.put("hasNextPage", false);
			pageInfo.put("hasPreviousPage", false);
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);

			Map<String, Object> connection = new HashMap<>();
			connection.put("edges", new ArrayList<>());
			connection.put("pageInfo", pageInfo);
			connection.put("totalCount", 0);

			Map<String, Object> result = new HashMap<>();
			result.put("references", connection);
			return result;
		}

		// Get property iterators for both reference types
		// Memory efficient approach using iterator.skip()
		PropertyIterator refProps = targetNode.getReferences();
		PropertyIterator weakRefProps = targetNode.getWeakReferences();

		// Calculate total count from both iterators
		long refCount = refProps.getSize();
		long weakRefCount = weakRefProps.getSize();
		long totalCount = refCount + weakRefCount;

		// Decode cursor to get starting position
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		// Build edges with cursors (using optimized field selection)
		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		int count = 0;

		// Skip to start position and build edges
		// First process regular references
		if (startPosition < refCount) {
			// Skip to start position in regular references
			if (startPosition > 0) {
				refProps.skip(startPosition);
			}

			// Add edges from regular references
			while (refProps.hasNext() && count < first) {
				Property prop = refProps.nextProperty();
				Node referencingNode = prop.getParent();
				if (referencingNode.getName().equals("jcr:content")) {
					referencingNode = referencingNode.getParent();
				}

				Map<String, Object> edge = new HashMap<>();
				edge.put("node", NodeMapper.toGraphQL(referencingNode, nodeSelection, principalResolver));
				edge.put("cursor", encodeCursor(currentPosition));

				edges.add(edge);
				currentPosition++;
				count++;
			}
		}

		// Then process weak references if needed
		if (count < first && startPosition < totalCount) {
			// Calculate position in weak references iterator
			long weakRefStartPos = Math.max(0, startPosition - refCount);

			if (weakRefStartPos > 0) {
				weakRefProps.skip(weakRefStartPos);
			}

			// Add edges from weak references
			while (weakRefProps.hasNext() && count < first) {
				Property prop = weakRefProps.nextProperty();
				Node referencingNode = prop.getParent();

				Map<String, Object> edge = new HashMap<>();
				edge.put("node", NodeMapper.toGraphQL(referencingNode, nodeSelection, principalResolver));
				edge.put("cursor", encodeCursor(currentPosition));

				edges.add(edge);
				currentPosition++;
				count++;
			}
		}

		// Build pageInfo
		// Check remaining items across both iterators (only for the range we iterated)
		boolean hasNextPage = (startPosition < refCount && refProps.hasNext()) || weakRefProps.hasNext();
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", hasNextPage);
		pageInfo.put("hasPreviousPage", startPosition > 0);

		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		// Build connection
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);

		Map<String, Object> result = new HashMap<>();
		result.put("references", connection);

		return result;
	}

	/**
	 * Execute accessControl query Returns access control entries for the specified
	 * node Example: { accessControl(path: "/content/page1") { entries { principal
	 * privileges allow } } }
	 */
	public Map<String, Object> executeAccessControlQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Extract path using simple regex
		Pattern pattern = Pattern.compile("accessControl\\s*\\(\\s*path\\s*:\\s*\"([^\"]+)\"");
		String path = extractPath(query, pattern, variables);

		if (path == null) {
			throw new IllegalArgumentException("Invalid accessControl query: path not found");
		}

		if (!session.nodeExists(path)) {
			throw new IllegalArgumentException("Node not found: " + path);
		}

		// Get access control manager
		AccessControlManager acm = session.getAccessControlManager();
		List<Map<String, Object>> entries = new ArrayList<>();

		// Get access control policies
		AccessControlPolicy[] policies = acm.getPolicies(path);
		for (AccessControlPolicy policy : policies) {
			if (policy instanceof AccessControlList) {
				AccessControlList acl = (AccessControlList) policy;
				AccessControlEntry[] aclEntries = acl.getAccessControlEntries();

				for (AccessControlEntry entry : aclEntries) {
					Map<String, Object> entryMap = new HashMap<>();

					// Build principal object with id, displayName, isGroup
					String principalName = entry.getPrincipal().getName();
					boolean isGroup = entry.getPrincipal() instanceof org.mintjams.jcr.security.GroupPrincipal;
					boolean isRole = entry.getPrincipal() instanceof org.mintjams.jcr.security.RolePrincipal;
					Map<String, Object> principalMap = new HashMap<>();
					principalMap.put("id", principalName);
					principalMap.put("displayName", principalResolver.resolve(principalName, isGroup, isRole));
					principalMap.put("isGroup", isGroup);
					principalMap.put("isRole", isRole);
					entryMap.put("principal", principalMap);

					// Get privileges
					List<String> privileges = new ArrayList<>();
					for (Privilege privilege : entry.getPrivileges()) {
						privileges.add(privilege.getName());
					}
					entryMap.put("privileges", privileges);

					// Check if this is allow or deny using MintJams extension
					if (entry instanceof org.mintjams.jcr.security.AccessControlEntry) {
						entryMap.put("allow", ((org.mintjams.jcr.security.AccessControlEntry) entry).isAllow());
					} else {
						entryMap.put("allow", true);
					}

					entries.add(entryMap);
				}
			}
		}

		// Build response
		Map<String, Object> aclData = new HashMap<>();
		aclData.put("entries", entries);

		Map<String, Object> result = new HashMap<>();
		result.put("accessControl", aclData);

		return result;
	}

	/**
	 * Execute effectiveAccessControl query
	 * Returns hierarchical access control entries (current path + all ancestor paths)
	 * Example: { effectiveAccessControl(path: "/content/page1") { path entries { principal privileges allow } } }
	 */
	public Map<String, Object> executeEffectiveAccessControlQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Extract path - try literal pattern first, then variable pattern
		String path = null;
		Pattern literalPattern = Pattern.compile("effectiveAccessControl\\s*\\(\\s*path\\s*:\\s*\"([^\"]+)\"");
		Matcher literalMatcher = literalPattern.matcher(query);
		if (literalMatcher.find()) {
			path = resolveVariable(literalMatcher.group(1), variables);
		}
		if (path == null) {
			Pattern varPattern = Pattern.compile("effectiveAccessControl\\s*\\(\\s*path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher varMatcher = varPattern.matcher(query);
			if (varMatcher.find()) {
				String varName = varMatcher.group(1);
				path = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (path == null) {
			throw new IllegalArgumentException("Invalid effectiveAccessControl query: path not found");
		}

		if (!session.nodeExists(path)) {
			throw new IllegalArgumentException("Node not found: " + path);
		}

		// Get effective policies (includes current path + ancestor paths)
		AccessControlManager acm = session.getAccessControlManager();
		AccessControlPolicy[] policies = acm.getEffectivePolicies(path);

		List<Map<String, Object>> policyList = new ArrayList<>();
		for (AccessControlPolicy policy : policies) {
			if (policy instanceof AccessControlList) {
				AccessControlList acl = (AccessControlList) policy;

				// Get path from MintJams extension
				String policyPath = null;
				if (policy instanceof org.mintjams.jcr.security.AccessControlPolicy) {
					policyPath = ((org.mintjams.jcr.security.AccessControlPolicy) policy).getPath();
				}

				List<Map<String, Object>> entries = new ArrayList<>();
				AccessControlEntry[] aclEntries = acl.getAccessControlEntries();
				for (AccessControlEntry entry : aclEntries) {
					Map<String, Object> entryMap = new HashMap<>();

					// Build principal object with id, displayName, isGroup
					String principalName = entry.getPrincipal().getName();
					boolean isGroup = entry.getPrincipal() instanceof org.mintjams.jcr.security.GroupPrincipal;
					boolean isRole = entry.getPrincipal() instanceof org.mintjams.jcr.security.RolePrincipal;
					Map<String, Object> principalMap = new HashMap<>();
					principalMap.put("id", principalName);
					principalMap.put("displayName", principalResolver.resolve(principalName, isGroup, isRole));
					principalMap.put("isGroup", isGroup);
					principalMap.put("isRole", isRole);
					entryMap.put("principal", principalMap);

					List<String> privileges = new ArrayList<>();
					for (Privilege privilege : entry.getPrivileges()) {
						privileges.add(privilege.getName());
					}
					entryMap.put("privileges", privileges);

					if (entry instanceof org.mintjams.jcr.security.AccessControlEntry) {
						entryMap.put("allow", ((org.mintjams.jcr.security.AccessControlEntry) entry).isAllow());
					} else {
						entryMap.put("allow", true);
					}

					entries.add(entryMap);
				}

				Map<String, Object> policyData = new HashMap<>();
				policyData.put("path", policyPath);
				policyData.put("entries", entries);
				policyList.add(policyData);
			}
		}

		Map<String, Object> result = new HashMap<>();
		result.put("effectiveAccessControl", policyList);

		return result;
	}

	/**
	 * Execute searchPrincipals query
	 * Searches for users and groups by keyword
	 * Example: { searchPrincipals(keyword: "admin", offset: 0, limit: 20) { identifier isGroup } }
	 */
	public Map<String, Object> executeSearchPrincipalsQuery(GraphQLRequest request) throws Exception {
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Extract keyword - try literal pattern first, then variable pattern
		String keyword = null;
		Pattern keywordLiteralPattern = Pattern.compile("searchPrincipals\\s*\\([^)]*keyword\\s*:\\s*\"([^\"]+)\"");
		Matcher keywordLiteralMatcher = keywordLiteralPattern.matcher(query);
		if (keywordLiteralMatcher.find()) {
			keyword = keywordLiteralMatcher.group(1);
		}
		if (keyword == null) {
			Pattern keywordVarPattern = Pattern.compile("searchPrincipals\\s*\\([^)]*keyword\\s*:\\s*\\$([^\\s,)]+)");
			Matcher keywordVarMatcher = keywordVarPattern.matcher(query);
			if (keywordVarMatcher.find()) {
				String varName = keywordVarMatcher.group(1);
				keyword = variables != null ? (String) variables.get(varName) : null;
			}
		}

		// Extract offset and limit - try literal first, then variables
		long offset = 0;
		long limit = 20;
		Pattern offsetPattern = Pattern.compile("offset\\s*:\\s*(\\d+)");
		Matcher offsetMatcher = offsetPattern.matcher(query);
		if (offsetMatcher.find()) {
			offset = Long.parseLong(offsetMatcher.group(1));
		} else if (variables != null && variables.containsKey("offset") && variables.get("offset") != null) {
			offset = ((Number) variables.get("offset")).longValue();
		}
		Pattern limitPattern = Pattern.compile("limit\\s*:\\s*(\\d+)");
		Matcher limitMatcher = limitPattern.matcher(query);
		if (limitMatcher.find()) {
			limit = Long.parseLong(limitMatcher.group(1));
		} else if (variables != null && variables.containsKey("limit") && variables.get("limit") != null) {
			limit = ((Number) variables.get("limit")).longValue();
		}

		// Build XPath query for system workspace
		String xpath;
		if (keyword != null && !keyword.trim().isEmpty()) {
			// Search by keyword - look for identifier property containing keyword
			String escapedKeyword = keyword.replace("\\", "\\\\").replace("'", "\\'");
			xpath = """
					/jcr:root/home//*[
						@identifier 
						and (
							jcr:contains(@identifier, '%s') 
							or jcr:contains(@displayName, '%s')
						) 
						and (@isGroup or @isRole)
					]
					""".formatted(escapedKeyword, escapedKeyword);
		} else {
			// List all principals
			xpath = "/jcr:root/home//*[@identifier and (@isGroup or @isRole)]";
		}

		// Login to system workspace
		javax.jcr.Session systemSession = org.mintjams.rt.cms.internal.CmsService.getRepository()
				.login(new org.mintjams.rt.cms.internal.security.CmsServiceCredentials(session.getUserID()), "system");

		try {
			QueryManager qm = systemSession.getWorkspace().getQueryManager();
			Query xpathQuery = qm.createQuery(xpath, Query.XPATH);
			QueryResult qr = xpathQuery.execute();

			List<Map<String, Object>> principals = new ArrayList<>();
			NodeIterator nodes = qr.getNodes();
			long skipped = 0;
			long count = 0;
			while (nodes.hasNext()) {
				Node node = nodes.nextNode();
				if (!JCRs.isContentNode(node)) {
					node = JCRs.getContentNode(node);
				}

				if (!node.hasProperty("identifier")) {
					continue;
				}

				// Apply offset
				if (skipped < offset) {
					skipped++;
					continue;
				}

				// Apply limit
				if (count >= limit) {
					break;
				}

				Map<String, Object> principal = new HashMap<>();
				String identifier = node.getProperty("identifier").getString();
				boolean isGroup = node.hasProperty("isGroup") && node.getProperty("isGroup").getBoolean();
				boolean isRole = node.hasProperty("isRole") && node.getProperty("isRole").getBoolean();
				principal.put("identifier", identifier);
				principal.put("isGroup", isGroup);
				principal.put("isRole", isRole);
				// Service accounts now live in the identity store like any other
				// principal, marked by the isService property on their profile
				// (absent means false).
				principal.put("isService", node.hasProperty("isService")
						&& node.getProperty("isService").getBoolean());
				principal.put("displayName", node.hasProperty("displayName")
						? node.getProperty("displayName").getString() : null);
				principals.add(principal);
				count++;
			}

			Map<String, Object> result = new HashMap<>();
			result.put("searchPrincipals", principals);

			return result;
		} finally {
			systemSession.logout();
		}
	}

	/**
	 * Execute versionHistory query
	 * Retrieves version history for a versionable node with edges/pageInfo format
	 * Example: { versionHistory(path: "/content/page1") { edges { node { name created createdBy } cursor } pageInfo { hasNextPage } totalCount baseVersion { name created } } }
	 */
	public Map<String, Object> executeVersionHistoryQuery(GraphQLRequest request) throws Exception {
		// Extract path from query
		String query = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Pattern: versionHistory(path: "...") or versionHistory(path: $path)
		Pattern pattern = Pattern.compile("versionHistory\\(\\s*path\\s*:\\s*\"([^\"]+)\"");
		String path = extractPath(query, pattern, variables);

		if (path == null) {
			// Try variable pattern
			pattern = Pattern.compile("versionHistory\\(\\s*path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher matcher = pattern.matcher(query);
			if (matcher.find()) {
				String varName = matcher.group(1);
				path = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (path == null) {
			throw new IllegalArgumentException("path is required");
		}

		if (!this.session.nodeExists(path)) {
			throw new IllegalArgumentException("Node not found: " + path);
		}

		Node node = this.session.getNode(path);

		// Check if node is versionable
		if (!node.isNodeType("mix:versionable")) {
			throw new IllegalArgumentException("Node is not versionable: " + path);
		}

		// Get VersionManager
		VersionManager versionManager = this.session.getWorkspace().getVersionManager();

		// Get version history
		VersionHistory versionHistory = versionManager.getVersionHistory(path);

		// Build versions list in edges format
		List<Map<String, Object>> edges = new ArrayList<>();
		VersionIterator versionIterator = versionHistory.getAllVersions();
		int index = 0;

		while (versionIterator.hasNext()) {
			Version version = versionIterator.nextVersion();

			// Skip root version (jcr:rootVersion)
			if (version.getName().equals("jcr:rootVersion")) {
				continue;
			}

			Map<String, Object> versionData = new HashMap<>();
			versionData.put("name", version.getName());

			// Get created date in ISO8601 format
			if (version.hasProperty("jcr:created")) {
				java.util.Calendar createdCal = version.getProperty("jcr:created").getDate();
				versionData.put("created", ISO8601.format(createdCal));
			}

			// Get createdBy from frozen node
			Node frozenNode = version.getFrozenNode();
			if (frozenNode != null) {
				if (frozenNode.hasProperty("jcr:createdBy")) {
					versionData.put("createdBy", frozenNode.getProperty("jcr:createdBy").getString());
				}
				versionData.put("frozenNodePath", frozenNode.getPath());
			}

			// Get predecessor versions
			Version[] predecessors = version.getPredecessors();
			List<String> predecessorNames = new ArrayList<>();
			for (Version pred : predecessors) {
				if (!pred.getName().equals("jcr:rootVersion")) {
					predecessorNames.add(pred.getName());
				}
			}
			versionData.put("predecessors", predecessorNames);

			// Get successor versions
			Version[] successors = version.getSuccessors();
			List<String> successorNames = new ArrayList<>();
			for (Version succ : successors) {
				successorNames.add(succ.getName());
			}
			versionData.put("successors", successorNames);

			// Build edge with cursor
			Map<String, Object> edge = new HashMap<>();
			edge.put("node", versionData);
			edge.put("cursor", Base64.getEncoder().encodeToString(("version:" + index).getBytes()));
			edges.add(edge);
			index++;
		}

		// Get base version (current version)
		Version baseVersion = versionManager.getBaseVersion(path);
		Map<String, Object> baseVersionData = null;
		if (baseVersion != null) {
			baseVersionData = new HashMap<>();
			baseVersionData.put("name", baseVersion.getName());
			if (baseVersion.hasProperty("jcr:created")) {
				java.util.Calendar createdCal = baseVersion.getProperty("jcr:created").getDate();
				baseVersionData.put("created", ISO8601.format(createdCal));
			}
		}

		// Build pageInfo
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", false);
		pageInfo.put("hasPreviousPage", false);
		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		}

		// Build response
		Map<String, Object> historyData = new HashMap<>();
		historyData.put("edges", edges);
		historyData.put("pageInfo", pageInfo);
		historyData.put("totalCount", edges.size());
		historyData.put("baseVersion", baseVersionData);
		historyData.put("versionableUuid", versionHistory.getVersionableIdentifier());

		Map<String, Object> result = new HashMap<>();
		result.put("versionHistory", historyData);

		return result;
	}

	/**
	 * Extract path (with variable support)
	 */
	private String extractPath(String query, Pattern pattern, Map<String, Object> variables) {
		Matcher matcher = pattern.matcher(query);
		if (matcher.find()) {
			String path = matcher.group(1);
			return resolveVariable(path, variables);
		}
		return null;
	}

	/**
	 * Resolve variable Example: $path -> variables["path"]
	 */
	private String resolveVariable(String value, Map<String, Object> variables) {
		if (value == null) {
			return null;
		}

		if (value.startsWith("$")) {
			String varName = value.substring(1);
			Object varValue = variables.get(varName);
			return varValue != null ? varValue.toString() : null;
		}

		return value;
	}

	/**
	 * Execute XPath search query with field selection optimization
	 * Example: { xpath(query: "//element(*, nt:file)", first: 20, after: "cursor") { edges { node { path name } cursor } pageInfo { hasNextPage } totalCount } }
	 */
	public Map<String, Object> executeXPathQuery(GraphQLRequest request) throws Exception {
		String queryStr = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Parse query to extract node selection
		SelectionSet nodeSelection = extractNodeSelection(request);

		// Extract query string - try literal pattern first, then variable pattern
		String jcrQuery = null;
		Pattern literalPattern = Pattern.compile("xpath\\s*\\(\\s*query\\s*:\\s*\"([^\"]+)\"");
		Matcher literalMatcher = literalPattern.matcher(queryStr);
		if (literalMatcher.find()) {
			jcrQuery = resolveVariable(literalMatcher.group(1), variables);
		}

		if (jcrQuery == null) {
			// Try variable pattern: xpath(query: $query, ...)
			Pattern varPattern = Pattern.compile("xpath\\s*\\(\\s*query\\s*:\\s*\\$([^\\s,)]+)");
			Matcher varMatcher = varPattern.matcher(queryStr);
			if (varMatcher.find()) {
				String varName = varMatcher.group(1);
				jcrQuery = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (jcrQuery == null) {
			throw new IllegalArgumentException("Invalid xpath query: query parameter not found " + queryStr);
		}

		// Extract pagination parameters
		int first = 20; // default
		String afterCursor = null;

		// Try literal first, then variable pattern for 'first'
		Pattern firstPattern = Pattern.compile("first\\s*:\\s*(\\d+)");
		Matcher firstMatcher = firstPattern.matcher(queryStr);
		if (firstMatcher.find()) {
			first = Integer.parseInt(firstMatcher.group(1));
		} else {
			// Try variable pattern: first: $first
			Pattern firstVarPattern = Pattern.compile("first\\s*:\\s*\\$([^\\s,)]+)");
			Matcher firstVarMatcher = firstVarPattern.matcher(queryStr);
			if (firstVarMatcher.find()) {
				String varName = firstVarMatcher.group(1);
				Object varValue = variables != null ? variables.get(varName) : null;
				if (varValue != null) {
					first = varValue instanceof Number ? ((Number) varValue).intValue() : Integer.parseInt(varValue.toString());
				}
			}
		}

		// Try literal first, then variable pattern for 'after'
		Pattern afterPattern = Pattern.compile("after\\s*:\\s*\"([^\"]+)\"");
		Matcher afterMatcher = afterPattern.matcher(queryStr);
		if (afterMatcher.find()) {
			afterCursor = resolveVariable(afterMatcher.group(1), variables);
		} else {
			// Try variable pattern: after: $after
			Pattern afterVarPattern = Pattern.compile("after\\s*:\\s*\\$([^\\s,)]+)");
			Matcher afterVarMatcher = afterVarPattern.matcher(queryStr);
			if (afterVarMatcher.find()) {
				String varName = afterVarMatcher.group(1);
				afterCursor = variables != null ? (String) variables.get(varName) : null;
			}
		}

		// Execute query
		QueryManager queryManager = session.getWorkspace().getQueryManager();
		Query query = queryManager.createQuery(jcrQuery, Query.XPATH);
		QueryResult queryResult = query.execute();

		// Get node iterator and total count
		NodeIterator nodeIterator = queryResult.getNodes();
		long totalCount = nodeIterator.getSize();

		// Calculate pagination
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		// Skip to start position (memory efficient)
		if (startPosition > 0) {
			nodeIterator.skip(startPosition);
		}

		// Build edges with optimized field selection (only fetch 'first' items)
		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		int count = 0;

		while (nodeIterator.hasNext() && count < first) {
			Node node = nodeIterator.nextNode();

			Map<String, Object> edge = new HashMap<>();
			edge.put("node", NodeMapper.toGraphQL(node, nodeSelection, principalResolver));
			edge.put("cursor", encodeCursor(currentPosition));

			edges.add(edge);
			currentPosition++;
			count++;
		}

		// Build pageInfo
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", nodeIterator.hasNext());
		pageInfo.put("hasPreviousPage", startPosition > 0);

		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		// Build connection
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);

		Map<String, Object> result = new HashMap<>();
		result.put("xpath", connection);

		return result;
	}

	// Pattern: apps(path: "...", first: N, after: "...")
	private static final Pattern APPS_PATH_LITERAL_PATTERN = Pattern
			.compile("apps\\s*\\([^)]*path\\s*:\\s*\"([^\"]+)\"");
	private static final Pattern APPS_PATH_VAR_PATTERN = Pattern
			.compile("apps\\s*\\([^)]*path\\s*:\\s*\\$([^\\s,)]+)");

	/**
	 * Execute the Webtop application listing query as a Relay-style connection.
	 *
	 * Each Webtop app is a directory under {@code path} that contains an
	 * {@code app.yml} descriptor. This resolver discovers those descriptors,
	 * parses them server-side, and resolves the derived fields the client used
	 * to gather with one request per app (icon fallback, index.html modified
	 * time). The whole page is returned in a single round trip. An app whose
	 * descriptor names {@code roles} is listed only for the holders of one of
	 * them and for administrators (see {@link AppRoles}).
	 *
	 * Example:
	 * {@code apps(path: "/usr/share/webtop/apps", first: 100, after: "cursor") {
	 *   edges { node { identifier name title icon path relPath modified editor
	 *     contentTypes enableStartMenu singleton customWindowControls fileHandles
	 *     minimumWidth minimumHeight hasWindow actions { identifier label icon }
	 *     widgets { identifier title entry width height layer } } cursor }
	 *   pageInfo { hasNextPage hasPreviousPage startCursor endCursor } totalCount } }
	 */
	public Map<String, Object> executeAppsQuery(GraphQLRequest request) throws Exception {
		String queryStr = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Apps root path (literal or variable)
		String appsPath = null;
		Matcher pathLiteral = APPS_PATH_LITERAL_PATTERN.matcher(queryStr);
		if (pathLiteral.find()) {
			appsPath = resolveVariable(pathLiteral.group(1), variables);
		} else {
			Matcher pathVar = APPS_PATH_VAR_PATTERN.matcher(queryStr);
			if (pathVar.find()) {
				String varName = pathVar.group(1);
				appsPath = variables != null ? (String) variables.get(varName) : null;
			}
		}
		if (appsPath == null || appsPath.isEmpty()) {
			throw new IllegalArgumentException("Invalid apps query: path parameter not found " + queryStr);
		}
		// Normalize: drop trailing slash so relPath computation is consistent
		while (appsPath.length() > 1 && appsPath.endsWith("/")) {
			appsPath = appsPath.substring(0, appsPath.length() - 1);
		}

		// Pagination parameters (default first=100 — the page size the Webtop uses)
		int first = 100;
		Pattern firstLiteral = Pattern.compile("first\\s*:\\s*(\\d+)");
		Matcher firstMatcher = firstLiteral.matcher(queryStr);
		if (firstMatcher.find()) {
			first = Integer.parseInt(firstMatcher.group(1));
		} else {
			Pattern firstVar = Pattern.compile("first\\s*:\\s*\\$([^\\s,)]+)");
			Matcher firstVarMatcher = firstVar.matcher(queryStr);
			if (firstVarMatcher.find()) {
				Object v = variables != null ? variables.get(firstVarMatcher.group(1)) : null;
				if (v != null) {
					first = v instanceof Number ? ((Number) v).intValue() : Integer.parseInt(v.toString());
				}
			}
		}
		if (first < 0) {
			first = 0;
		}

		String afterCursor = null;
		Pattern afterLiteral = Pattern.compile("after\\s*:\\s*\"([^\"]+)\"");
		Matcher afterMatcher = afterLiteral.matcher(queryStr);
		if (afterMatcher.find()) {
			afterCursor = resolveVariable(afterMatcher.group(1), variables);
		} else {
			Pattern afterVar = Pattern.compile("after\\s*:\\s*\\$([^\\s,)]+)");
			Matcher afterVarMatcher = afterVar.matcher(queryStr);
			if (afterVarMatcher.find()) {
				afterCursor = variables != null ? (String) variables.get(afterVarMatcher.group(1)) : null;
			}
		}

		// Discover app.yml descriptors via XPath, mirroring the legacy client query.
		if (!session.nodeExists(appsPath)) {
			return emptyConnection("apps");
		}
		String xpath = "/jcr:root" + appsPath + "//element(app.yml,nt:file)";
		QueryManager queryManager = session.getWorkspace().getQueryManager();
		Query query = queryManager.createQuery(xpath, Query.XPATH);
		QueryResult queryResult = query.execute();

		// The apps offered to the caller: an app.yml may name the roles it is
		// for (AppRoles). Positions and the count are those of this list.
		NodeIterator nodeIterator = queryResult.getNodes();
		List<Node> descriptorNodes = new ArrayList<>();
		List<Map<String, Object>> descriptors = new ArrayList<>();
		while (nodeIterator.hasNext()) {
			Node appYmlNode = nodeIterator.nextNode();
			Map<String, Object> data = parseAppDescriptor(appYmlNode);
			if (AppRoles.isOffered(session, data.get("roles"))) {
				descriptorNodes.add(appYmlNode);
				descriptors.add(data);
			}
		}
		long totalCount = descriptorNodes.size();

		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		while (currentPosition < descriptorNodes.size() && edges.size() < first) {
			Map<String, Object> edge = new HashMap<>();
			edge.put("node", toAppNode(descriptorNodes.get(currentPosition), descriptors.get(currentPosition), appsPath));
			edge.put("cursor", encodeCursor(currentPosition));
			edges.add(edge);
			currentPosition++;
		}

		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", currentPosition < descriptorNodes.size());
		pageInfo.put("hasPreviousPage", startPosition > 0);
		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);

		Map<String, Object> result = new HashMap<>();
		result.put("apps", connection);
		return result;
	}

	private Map<String, Object> emptyConnection(String field) {
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", false);
		pageInfo.put("hasPreviousPage", false);
		pageInfo.put("startCursor", null);
		pageInfo.put("endCursor", null);

		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", new ArrayList<>());
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", 0L);

		Map<String, Object> result = new HashMap<>();
		result.put(field, connection);
		return result;
	}

	/**
	 * Build a single App node from its {@code app.yml} descriptor node. Derives
	 * the icon (falling back to a sibling {@code icon.svg}) and the modified time
	 * (from a sibling {@code index.html}, then the descriptor itself).
	 */
	@SuppressWarnings("unchecked")
	private Map<String, Object> toAppNode(Node appYmlNode, Map<String, Object> data, String appsPath) throws Exception {
		Node appDir = appYmlNode.getParent();
		String appHome = appDir.getPath();
		String name = appDir.getName();
		String relPath = name;
		if (appHome.length() > appsPath.length() && appHome.startsWith(appsPath + "/")) {
			relPath = appHome.substring(appsPath.length() + 1);
		}

		Map<String, Object> app = new HashMap<>();
		app.put("identifier", data.get("identifier"));
		app.put("name", name);
		app.put("title", data.get("title"));
		app.put("path", appHome);
		app.put("relPath", relPath);
		app.put("category", asStringOrNull(data.get("category")));
		app.put("editor", asBoolean(data.get("editor")));
		app.put("enableStartMenu", asBooleanOrNull(data.get("enableStartMenu")));
		app.put("singleton", asBoolean(data.get("singleton")));
		app.put("customWindowControls", asBoolean(data.get("customWindowControls")));
		app.put("fileHandles", asBoolean(data.get("fileHandles")));
		app.put("minimumWidth", asInteger(data.get("minimumWidth")));
		app.put("minimumHeight", asInteger(data.get("minimumHeight")));

		// contentTypes: list of strings
		List<String> contentTypes = new ArrayList<>();
		Object contentTypesObj = data.get("contentTypes");
		if (contentTypesObj instanceof List) {
			for (Object item : (List<Object>) contentTypesObj) {
				if (item != null) {
					contentTypes.add(item.toString());
				}
			}
		}
		app.put("contentTypes", contentTypes);

		// icon: explicit value, otherwise fall back to a sibling icon.svg
		Object iconObj = data.get("icon");
		String icon = (iconObj instanceof String && !((String) iconObj).isEmpty()) ? (String) iconObj : null;
		if (icon == null && appDir.hasNode("icon.svg")) {
			icon = "icon.svg";
		}
		app.put("icon", icon);

		// modified: prefer index.html, then the descriptor's own last-modified
		String modified = lastModified(appDir, "index.html");
		if (modified == null) {
			modified = contentLastModified(appYmlNode);
		}
		app.put("modified", modified);
		// hasWindow: the window is the app's index.html; an app of widgets,
		// extensions or Dashboard cards alone has none
		app.put("hasWindow", appDir.hasNode("index.html"));

		// actions: map keyed by action id -> list with the id folded in as identifier
		List<Map<String, Object>> actions = new ArrayList<>();
		Object actionsObj = data.get("actions");
		if (actionsObj instanceof Map) {
			for (Map.Entry<String, Object> entry : ((Map<String, Object>) actionsObj).entrySet()) {
				Map<String, Object> action = new LinkedHashMap<>();
				action.put("identifier", entry.getKey());
				if (entry.getValue() instanceof Map) {
					Map<String, Object> v = (Map<String, Object>) entry.getValue();
					action.put("label", v.get("label"));
					action.put("icon", v.get("icon"));
					action.put("title", v.get("title"));
					action.put("handler", v.get("handler"));
				}
				actions.add(action);
			}
		}
		app.put("actions", actions);

		app.put("widgets", AppWidgets.forApp(data));
		app.put("newFiles", AppNewFiles.forApp(data));
		app.put("extensions", org.mintjams.rt.cms.internal.extensions.FolderExtensions.fromDescriptor(data.get("extensions")));
		app.put("dashboard", org.mintjams.rt.cms.internal.dashboard.DashboardCards.forApp(appYmlNode.getSession(), relPath, data));

		return app;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> parseAppDescriptor(Node appYmlNode) {
		try {
			if (!appYmlNode.hasNode("jcr:content")) {
				return new HashMap<>();
			}
			Node content = appYmlNode.getNode("jcr:content");
			if (!content.hasProperty("jcr:data")) {
				return new HashMap<>();
			}
			try (InputStream in = content.getProperty("jcr:data").getBinary().getStream()) {
				Object parsed = new Load(LoadSettings.builder().build()).loadFromInputStream(in);
				if (parsed instanceof Map) {
					return (Map<String, Object>) parsed;
				}
			}
		} catch (Throwable ex) {
			// A malformed descriptor must not abort the whole listing.
		}
		return new HashMap<>();
	}

	private String lastModified(Node parent, String childName) throws Exception {
		if (!parent.hasNode(childName)) {
			return null;
		}
		return contentLastModified(parent.getNode(childName));
	}

	private String contentLastModified(Node fileNode) throws Exception {
		if (fileNode.hasNode("jcr:content")) {
			Node content = fileNode.getNode("jcr:content");
			if (content.hasProperty("jcr:lastModified")) {
				return formatDate(content.getProperty("jcr:lastModified").getDate());
			}
		}
		if (fileNode.hasProperty("jcr:lastModified")) {
			return formatDate(fileNode.getProperty("jcr:lastModified").getDate());
		}
		return null;
	}

	private static String formatDate(java.util.Calendar calendar) {
		return ISO8601.format(calendar);
	}

	private static boolean asBoolean(Object value) {
		if (value instanceof Boolean) {
			return (Boolean) value;
		}
		if (value instanceof String) {
			return Boolean.parseBoolean((String) value);
		}
		return false;
	}

	private static Boolean asBooleanOrNull(Object value) {
		if (value == null) {
			return null;
		}
		return asBoolean(value);
	}

	/** A non-empty string value, otherwise null (blank descriptor entries are treated as unset). */
	private static String asStringOrNull(Object value) {
		if (value instanceof String && !((String) value).isEmpty()) {
			return (String) value;
		}
		return null;
	}

	private static Integer asInteger(Object value) {
		if (value instanceof Number) {
			return ((Number) value).intValue();
		}
		if (value instanceof String) {
			try {
				return Integer.valueOf(((String) value).trim());
			} catch (NumberFormatException ex) {
				return null;
			}
		}
		return null;
	}

	/**
	 * Execute fulltext search query with field selection optimization
	 * Example: { search(text: "hello world", path: "/content", first: 20, after: "cursor") { edges { node { path name score } cursor } pageInfo { hasNextPage } totalCount } }
	 */
	public Map<String, Object> executeSearchQuery(GraphQLRequest request) throws Exception {
		String queryStr = request.getQuery();

		// Parse query to extract node selection
		SelectionSet nodeSelection = extractNodeSelection(request);
		Map<String, Object> variables = request.getVariables();

		// Extract search text - try literal pattern first, then variable pattern
		String searchText = null;
		Pattern textLiteralPattern = Pattern.compile("search\\s*\\([^)]*text\\s*:\\s*\"([^\"]+)\"");
		Matcher textLiteralMatcher = textLiteralPattern.matcher(queryStr);
		if (textLiteralMatcher.find()) {
			searchText = resolveVariable(textLiteralMatcher.group(1), variables);
		}

		if (searchText == null) {
			// Try variable pattern: text: $text
			Pattern textVarPattern = Pattern.compile("search\\s*\\([^)]*text\\s*:\\s*\\$([^\\s,)]+)");
			Matcher textVarMatcher = textVarPattern.matcher(queryStr);
			if (textVarMatcher.find()) {
				String varName = textVarMatcher.group(1);
				searchText = variables != null ? (String) variables.get(varName) : null;
			}
		}

		if (searchText == null) {
			throw new IllegalArgumentException("Invalid search query: text parameter not found " + queryStr);
		}

		// Extract optional path parameter (search root) - try literal first, then variable
		String searchPath = "/";
		Pattern pathLiteralPattern = Pattern.compile("path\\s*:\\s*\"([^\"]+)\"");
		Matcher pathLiteralMatcher = pathLiteralPattern.matcher(queryStr);
		if (pathLiteralMatcher.find()) {
			searchPath = resolveVariable(pathLiteralMatcher.group(1), variables);
		} else {
			// Try variable pattern: path: $path
			Pattern pathVarPattern = Pattern.compile("[^a-z]path\\s*:\\s*\\$([^\\s,)]+)");
			Matcher pathVarMatcher = pathVarPattern.matcher(queryStr);
			if (pathVarMatcher.find()) {
				String varName = pathVarMatcher.group(1);
				String varValue = variables != null ? (String) variables.get(varName) : null;
				if (varValue != null) {
					searchPath = varValue;
				}
			}
		}

		// Extract pagination parameters
		int first = 20; // default
		String afterCursor = null;

		// Try literal first, then variable pattern for 'first'
		Pattern firstPattern = Pattern.compile("first\\s*:\\s*(\\d+)");
		Matcher firstMatcher = firstPattern.matcher(queryStr);
		if (firstMatcher.find()) {
			first = Integer.parseInt(firstMatcher.group(1));
		} else {
			// Try variable pattern: first: $first
			Pattern firstVarPattern = Pattern.compile("first\\s*:\\s*\\$([^\\s,)]+)");
			Matcher firstVarMatcher = firstVarPattern.matcher(queryStr);
			if (firstVarMatcher.find()) {
				String varName = firstVarMatcher.group(1);
				Object varValue = variables != null ? variables.get(varName) : null;
				if (varValue != null) {
					first = varValue instanceof Number ? ((Number) varValue).intValue() : Integer.parseInt(varValue.toString());
				}
			}
		}

		// Try literal first, then variable pattern for 'after'
		Pattern afterPattern = Pattern.compile("after\\s*:\\s*\"([^\"]+)\"");
		Matcher afterMatcher = afterPattern.matcher(queryStr);
		if (afterMatcher.find()) {
			afterCursor = resolveVariable(afterMatcher.group(1), variables);
		} else {
			// Try variable pattern: after: $after
			Pattern afterVarPattern = Pattern.compile("after\\s*:\\s*\\$([^\\s,)]+)");
			Matcher afterVarMatcher = afterVarPattern.matcher(queryStr);
			if (afterVarMatcher.find()) {
				String varName = afterVarMatcher.group(1);
				afterCursor = variables != null ? (String) variables.get(varName) : null;
			}
		}

		// Build XPath query for fulltext search
		if (Strings.isEmpty(searchPath)) {
			// Use root path
			searchPath = "";
		} else if (!searchPath.startsWith("/")) {
			throw new IllegalArgumentException("Invalid search path: " + searchPath);
		} else if (searchPath.endsWith("/")) {
			// Remove trailing slash
			searchPath = searchPath.substring(0, searchPath.length() - 1);
		}
		if (!Strings.isEmpty(searchPath)) {
			searchPath = "/jcr:root" + searchPath;
		}
		String xpathQuery = searchPath + "//element(*, nt:file)[jcr:contains(., '" + searchText.replace("\\", "\\\\").replace("'", "\\'") + "')]";

		// Execute XPath query
		QueryManager queryManager = session.getWorkspace().getQueryManager();
		Query query = queryManager.createQuery(xpathQuery, Query.XPATH);
		QueryResult queryResult = query.execute();

		// Get row iterator - memory efficient approach using iterator.skip()
		RowIterator rowIterator = queryResult.getRows();
		long totalCount = rowIterator.getSize();

		// Calculate pagination
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		// Skip to start position (memory efficient)
		if (startPosition > 0) {
			rowIterator.skip(startPosition);
		}

		// Build edges with optimized field selection (only fetch 'first' items)
		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		int count = 0;

		while (rowIterator.hasNext() && count < first) {
			Row row = rowIterator.nextRow();
			Node node = row.getNode();
			double score = row.getScore();

			Map<String, Object> nodeData = NodeMapper.toGraphQL(node, nodeSelection, principalResolver);
			nodeData.put("score", score);

			Map<String, Object> edge = new HashMap<>();
			edge.put("node", nodeData);
			edge.put("cursor", encodeCursor(currentPosition));

			edges.add(edge);
			currentPosition++;
			count++;
		}

		// Build pageInfo
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", rowIterator.hasNext());
		pageInfo.put("hasPreviousPage", startPosition > 0);

		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		// Build connection
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);

		Map<String, Object> result = new HashMap<>();
		result.put("search", connection);

		return result;
	}

	/**
	 * Execute generic query with specified language and field selection optimization
	 * Supports: XPath, JCR-SQL2, SQL (deprecated)
	 * Example: { query(statement: "SELECT * FROM [nt:base]", language: "JCR-SQL2", first: 20) { edges { node { path name } cursor } pageInfo { hasNextPage } totalCount } }
	 */
	public Map<String, Object> executeGenericQuery(GraphQLRequest request) throws Exception {
		String queryStr = request.getQuery();
		Map<String, Object> variables = request.getVariables();

		// Parse query to extract node selection
		SelectionSet nodeSelection = extractNodeSelection(request);

		// Extract query statement
		Pattern statementPattern = Pattern.compile("query\\s*\\([^)]*statement\\s*:\\s*\"([^\"]+)\"");
		Matcher statementMatcher = statementPattern.matcher(queryStr);
		if (!statementMatcher.find()) {
			throw new IllegalArgumentException("Invalid query: statement parameter not found");
		}
		String statement = resolveVariable(statementMatcher.group(1), variables);

		// Extract language parameter (required for generic query)
		String language = Query.JCR_SQL2; // default
		Pattern languagePattern = Pattern.compile("language\\s*:\\s*\"([^\"]+)\"");
		Matcher languageMatcher = languagePattern.matcher(queryStr);
		if (languageMatcher.find()) {
			String langParam = resolveVariable(languageMatcher.group(1), variables);
			language = normalizeLanguage(langParam);
		}

		// Extract pagination parameters
		int first = 20; // default
		String afterCursor = null;

		Pattern firstPattern = Pattern.compile("first\\s*:\\s*(\\d+)");
		Matcher firstMatcher = firstPattern.matcher(queryStr);
		if (firstMatcher.find()) {
			first = Integer.parseInt(firstMatcher.group(1));
		}

		Pattern afterPattern = Pattern.compile("after\\s*:\\s*\"([^\"]+)\"");
		Matcher afterMatcher = afterPattern.matcher(queryStr);
		if (afterMatcher.find()) {
			afterCursor = resolveVariable(afterMatcher.group(1), variables);
		}

		// Execute query
		QueryManager queryManager = session.getWorkspace().getQueryManager();
		Query query = queryManager.createQuery(statement, language);
		QueryResult queryResult = query.execute();

		// Get node iterator and total count
		NodeIterator nodeIterator = queryResult.getNodes();
		long totalCount = nodeIterator.getSize();

		// Calculate pagination
		int startPosition = 0;
		if (afterCursor != null && !afterCursor.isEmpty()) {
			startPosition = decodeCursor(afterCursor) + 1;
		}

		// Skip to start position (memory efficient)
		if (startPosition > 0) {
			nodeIterator.skip(startPosition);
		}

		// Build edges with optimized field selection (only fetch 'first' items)
		List<Map<String, Object>> edges = new ArrayList<>();
		int currentPosition = startPosition;
		int count = 0;

		while (nodeIterator.hasNext() && count < first) {
			Node node = nodeIterator.nextNode();

			Map<String, Object> edge = new HashMap<>();
			edge.put("node", NodeMapper.toGraphQL(node, nodeSelection, principalResolver));
			edge.put("cursor", encodeCursor(currentPosition));

			edges.add(edge);
			currentPosition++;
			count++;
		}

		// Build pageInfo
		Map<String, Object> pageInfo = new HashMap<>();
		pageInfo.put("hasNextPage", nodeIterator.hasNext());
		pageInfo.put("hasPreviousPage", startPosition > 0);

		if (!edges.isEmpty()) {
			pageInfo.put("startCursor", edges.get(0).get("cursor"));
			pageInfo.put("endCursor", edges.get(edges.size() - 1).get("cursor"));
		} else {
			pageInfo.put("startCursor", null);
			pageInfo.put("endCursor", null);
		}

		// Build connection
		Map<String, Object> connection = new HashMap<>();
		connection.put("edges", edges);
		connection.put("pageInfo", pageInfo);
		connection.put("totalCount", totalCount);

		Map<String, Object> result = new HashMap<>();
		result.put("query", connection);

		return result;
	}

	/**
	 * Normalize query language parameter
	 * Supports user-friendly aliases
	 */
	private String normalizeLanguage(String language) {
		if (language == null || language.isEmpty()) {
			return Query.JCR_SQL2; // default
		}

		// Normalize to uppercase for comparison
		String normalized = language.toUpperCase().trim();

		// Support various formats
		switch (normalized) {
			case "XPATH":
			case "JCR-XPATH":
				return Query.XPATH;

			case "SQL2":
			case "JCR-SQL2":
			case "JCRSQL2":
				return Query.JCR_SQL2;

			case "SQL":
			case "JCR-SQL":
			case "JCRSQL":
				return Query.SQL; // deprecated but still supported

			default:
				// Try to use as-is (for future language support)
				return language;
		}
	}

	/**
	 * Helper method to extract node selection from edges.node
	 * Common pattern for connection queries (children, search, xpath, etc.)
	 */
	private SelectionSet extractNodeSelection(GraphQLRequest request) {
		try {
			Operation operation = parser.parse(request.getQuery(), request.getVariables());
			Field rootField = operation.getRootField();
			if (rootField == null) {
				return null;
			}

			SelectionSet rootSelection = rootField.getSelectionSet();
			if (rootSelection == null || !rootSelection.hasField("edges")) {
				return null;
			}

			SelectionSet edgesSelection = rootSelection.getNestedSelectionSet("edges");
			if (edgesSelection == null || !edgesSelection.hasField("node")) {
				return null;
			}

			return edgesSelection.getNestedSelectionSet("node");
		} catch (Throwable ex) {
			// If parsing fails, return null (fallback to include all fields)
			return null;
		}
	}
}
