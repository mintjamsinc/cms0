package org.mintjams.rt.jcr.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.util.Calendar;
import java.util.UUID;

import javax.jcr.ItemNotFoundException;
import javax.jcr.Node;
import javax.jcr.Repository;
import javax.jcr.RepositoryException;
import javax.jcr.Session;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mintjams.jcr.ImportContentHandler;
import org.mintjams.jcr.security.AdminPrincipal;
import org.mintjams.jcr.security.AuthenticatedCredentials;
import org.osgi.framework.BundleContext;
import org.osgi.framework.FrameworkUtil;
import org.osgi.framework.ServiceReference;

/**
 * Verifies that a node removed in the current transaction no longer holds its
 * identifier before the save: it is not found by identifier, a node may be
 * recreated with the same identifier, and references to the recreated node
 * pass the save. An import that overwrites a tree holding referenceable nodes
 * relies on all three — it removes the existing tree and recreates its nodes
 * with their archived identifiers — and once aborted with "A node with
 * identifier already exists" because the removed node still counted as taken.
 */
public class JcrRemoveThenRecreateTest {

	private static final String FOLDER = "nt:folder";
	private static final String FILE = "nt:file";
	private static final String UNSTRUCTURED = "nt:unstructured";
	private static final String CONTENT = "jcr:content";
	private static final String REFERENCEABLE = "mix:referenceable";

	private BundleContext bundleContext;
	private Repository repository;
	private ServiceReference<Repository> repositoryServiceRef;

	private Session session;
	private Node testRoot;
	private String testRootPath;

	@Before
	public void setUp() throws Exception {
		String basePath = System.getProperty("jcr.test.path", "/");
		bundleContext = FrameworkUtil.getBundle(getClass()).getBundleContext();
		repositoryServiceRef = bundleContext.getServiceReference(Repository.class);
		if (repositoryServiceRef != null) {
			repository = bundleContext.getService(repositoryServiceRef);
		}
		if (repository == null) {
			return;
		}

		try {
			session = repository.login(new AuthenticatedCredentials(new AdminPrincipal() {
				@Override
				public String getName() {
					return "admin";
				}
			}));
			testRoot = session.getNode(basePath).addNode("jcrRemoveThenRecreateTest-" + UUID.randomUUID(), FOLDER);
			session.save();
			testRootPath = testRoot.getPath();
		} catch (RepositoryException ex) {
			System.out.println("[JcrRemoveThenRecreateTest] No writable admin session: " + ex.getMessage());
			if (session != null && session.isLive()) {
				try {
					session.refresh(false);
				} catch (RepositoryException ignore) {
				}
				session.logout();
			}
			session = null;
			testRoot = null;
		}
	}

	@After
	public void tearDown() {
		try {
			if (session != null && session.isLive() && testRootPath != null) {
				session.refresh(false);
				if (session.nodeExists(testRootPath)) {
					session.getNode(testRootPath).remove();
					session.save();
				}
			}
		} catch (Exception ignore) {
		}
		if (session != null && session.isLive()) {
			session.logout();
		}
		session = null;
		testRoot = null;
		testRootPath = null;
		if (bundleContext != null && repositoryServiceRef != null) {
			bundleContext.ungetService(repositoryServiceRef);
			repositoryServiceRef = null;
		}
		repository = null;
		bundleContext = null;
	}

	private void requireWritable() {
		assumeTrue("No writable admin session for the remove-then-recreate tests.",
				session != null && session.isLive() && testRoot != null);
	}

	/** A referenceable file, the shape of a file carried with its identifier. */
	private Node addReferenceable(Node folder, String name) throws RepositoryException {
		Node file = folder.addNode(name, FILE);
		file.addMixin(REFERENCEABLE);
		stamp(file.addNode(CONTENT, UNSTRUCTURED));
		return file;
	}

	/** A file whose content holds a REFERENCE property to the target. */
	private void addReferrer(Node folder, String name, Node target) throws RepositoryException {
		stamp(folder.addNode(name, FILE).addNode(CONTENT, UNSTRUCTURED)).setProperty("target", target);
	}

	/** The modification stamp the search index reads from a file's content. */
	private static Node stamp(Node content) throws RepositoryException {
		content.setProperty("jcr:lastModified", Calendar.getInstance());
		content.setProperty("jcr:lastModifiedBy", "admin");
		return content;
	}

	private void assertNotFoundByIdentifier(String identifier) throws RepositoryException {
		try {
			Node found = session.getNodeByIdentifier(identifier);
			fail("a removed node is still found by its identifier at " + found.getPath());
		} catch (ItemNotFoundException expected) {
		}
	}

	@Test
	public void testRemovedNodeIsNotFoundByIdentifierBeforeSave() throws Exception {
		requireWritable();

		Node folder = testRoot.addNode("folder", FOLDER);
		String identifier = addReferenceable(folder, "doc.txt").getIdentifier();
		session.save();

		// Removing the folder removes the file with it.
		folder.remove();
		assertNotFoundByIdentifier(identifier);

		// Discarding the removal brings the file back.
		session.refresh(false);
		assertEquals(testRootPath + "/folder/doc.txt", session.getNodeByIdentifier(identifier).getPath());
	}

	@Test
	public void testRecreateWithTheSameIdentifierInOneSave() throws Exception {
		requireWritable();

		String identifier = addReferenceable(testRoot, "doc.txt").getIdentifier();
		session.save();

		session.getNode(testRootPath + "/doc.txt").remove();
		Node recreated = ((org.mintjams.jcr.Node) testRoot).addNode("doc.txt", FILE, identifier);
		recreated.addMixin(REFERENCEABLE);
		stamp(recreated.addNode(CONTENT, UNSTRUCTURED));
		session.save();

		Node found = session.getNodeByIdentifier(identifier);
		assertEquals(testRootPath + "/doc.txt", found.getPath());
		assertEquals(identifier, found.getIdentifier());
	}

	@Test
	public void testImportOverwriteKeepsArchivedIdentifiers() throws Exception {
		requireWritable();

		String identifier = addTree();
		session.getNodeByIdentifier(identifier);

		// Import the same tree again over it, keeping the archived identifiers.
		importTree(identifier);
		session.save();

		Node found = session.getNodeByIdentifier(identifier);
		assertEquals(testRootPath + "/tree/doc.txt", found.getPath());
		assertTrue(found.isNodeType(REFERENCEABLE));
		assertEquals(identifier,
				session.getNode(testRootPath + "/tree/ref.txt/" + CONTENT).getProperty("target").getNode().getIdentifier());
	}

	@Test
	public void testImportOverwriteDryRunLeavesTheTree() throws Exception {
		requireWritable();

		String identifier = addTree();

		// A dry run stages the same import and discards it.
		importTree(identifier);
		session.refresh(false);

		assertEquals(testRootPath + "/tree/doc.txt", session.getNodeByIdentifier(identifier).getPath());
		assertTrue(session.nodeExists(testRootPath + "/tree/ref.txt"));
	}

	/**
	 * An existing tree: a folder holding a referenceable file and a file that
	 * references it. Returns the referenceable file's identifier.
	 */
	private String addTree() throws RepositoryException {
		Node tree = testRoot.addNode("tree", FOLDER);
		Node doc = addReferenceable(tree, "doc.txt");
		addReferrer(tree, "ref.txt", doc);
		session.save();
		return doc.getIdentifier();
	}

	private void importTree(String identifier) throws RepositoryException {
		try (ImportContentHandler handler = ((org.mintjams.jcr.Session) session).getImportContentHandler(
				ImportContentHandler.IMPORT_UUID_THROW_ON_COLLISION, ImportContentHandler.IMPORT_PATH_OVERWRITE)) {
			String treePath = testRootPath + "/tree";
			assertEquals(ImportContentHandler.Disposition.OVERWRITTEN,
					handler.importNode(testRootPath, "tree", FOLDER, null, null).getDisposition());

			ImportContentHandler.Result doc = handler.importNode(treePath, "doc.txt", FILE, identifier, null);
			assertEquals(ImportContentHandler.Disposition.CREATED, doc.getDisposition());
			doc.getNode().addMixin(REFERENCEABLE);
			stamp(handler.importNode(treePath + "/doc.txt", CONTENT, UNSTRUCTURED, null, null).getNode());

			handler.importNode(treePath, "ref.txt", FILE, null, null);
			stamp(handler.importNode(treePath + "/ref.txt", CONTENT, UNSTRUCTURED, null, null).getNode())
					.setProperty("target", doc.getNode());

			handler.checkInOverwritten();
		}
	}
}
