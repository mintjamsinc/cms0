package webtop.notices;

import java.security.Principal;
import java.security.SecureRandom;

/**
 * The notices of the Webtop's notification center, kept per user.
 *
 *   /home/users/<user>/notices/<id>    one file per notice, the notice as JSON
 *
 * A notice tells a user that something happened — a message for them, a task
 * assigned to them — and where a click goes (an app with launch options). It
 * is kept for the user it is for, so that the notification center shows the
 * same list on every desktop the user opens, and a notice read or dismissed
 * on one is read or dismissed on all.
 *
 * The list is in the user's home, which the user alone may read, so that it
 * goes with the user: deleting the user removes it with the home, and a user
 * made anew under the same id starts with none. The folder is created with
 * the first notice, as the user (ScriptAPI.createUserContext, which also
 * makes sure of the home in this workspace), since only the user may write
 * the home; it is granted to the notice service group then, which writes it
 * from then on. The user watches it with nodeChanged.
 *
 * Every write is made by the notice service user: a script publishes through
 * {@link #publish} with its own ScriptAPI, and the GraphQL resolvers
 * (etc/graphql/webtop/notices) act for the caller on the caller's own list.
 *
 * A notice carries texts, or i18n message references the Webtop resolves in
 * the reader's language (webtop-notifications.md); nothing here reads them.
 * The shape is checked, since a notice comes from any script: a title is
 * required, what is well-formed is kept and the rest dropped.
 *
 * At most MAX_KEPT notices are kept per user, the oldest going first; a new
 * notice with the key of an earlier one replaces it, read or not.
 *
 * A user's own app may publish to the user's own list ({@link #publishOwn}),
 * now or at a later time. A notice for a later time is held: it is kept in
 * the same folder with the time in notice:due, and is no part of the list
 * until the release route (etc/eip/routes/webtop/notices.xml) finds it due
 * and takes notice:due off ({@link #releaseDue}). Its id carries that time
 * from the start, so the notice reads as published then, and the desktops,
 * which watch the folder, take it as a new notice when it is released. At
 * most MAX_HELD notices are held per user, besides the MAX_KEPT published,
 * and none further ahead than a year. The key replaces held notices too.
 */
class Notices {

	static final String SERVICE_USER = 'webtop-notice-service-user';
	static final String SERVICE_GROUP = 'webtop-notice-service-group';
	static final String HOMES = '/home/users';
	static final String FOLDER = 'notices';
	static final String TYPE = 'application/vnd.mintjams.webtop.notice+json';
	static final String READ_PROPERTY = 'notice:read';
	static final String KEY_PROPERTY = 'notice:key';
	static final String APP_PROPERTY = 'notice:app';
	/** When a held notice is to be published; there is none on a published notice. */
	static final String DUE_PROPERTY = 'notice:due';
	static final String ALL_PRIVILEGES = 'jcr:all';

	static final int MAX_KEPT = 100;
	/** How many notices may be held for a later time per user, besides the MAX_KEPT published. */
	static final int MAX_HELD = 100;
	/** How far ahead a notice may be held, in years. */
	static final int MAX_AHEAD_YEARS = 1;
	/** How many due notices one pass of the release route publishes; the rest wait for the next pass. */
	static final int MAX_RELEASED = 50;
	static final int MAX_TEXT = 500;
	static final int MAX_SHORT = 255;
	static final int MAX_JSON = 16 * 1024;
	static final int MAX_RECIPIENTS = 100;
	/** How many buttons a notice may carry. */
	static final int MAX_ACTIONS = 3;
	static final List<String> ACTION_STYLES = ['primary', 'danger'];
	/** The sounds the Webtop plays for a notice: chime once, ring while its toast is shown. */
	static final List<String> SOUNDS = ['chime', 'ring'];

	private static final SecureRandom RANDOM = new SecureRandom();

	// --- publishing ---------------------------------------------------------------

	/**
	 * Keeps the notice for each recipient, a user id each. Returns the ids of
	 * the records written, one per recipient the notice reached; a recipient
	 * that is no user is skipped. scriptAPI is the ScriptAPI binding of the
	 * caller (in a resolver, context.getAttribute('ScriptAPI')).
	 */
	static List<String> publish(scriptAPI, Map notice, Collection<String> recipients) {
		Map checked = check(notice);
		List<String> users = usersOf(recipients);
		if (!users) {
			return [];
		}
		if (users.size() > MAX_RECIPIENTS) {
			throw new IllegalArgumentException("Too many recipients: ${users.size()} (at most ${MAX_RECIPIENTS})".toString());
		}
		List<String> ids = [];
		withService(scriptAPI) { service ->
			def session = service.session;
			Throwable failed = null;
			for (String user : users) {
				try {
					String id = record(scriptAPI, service, user, checked, null);
					if (id != null) {
						ids.add(id);
					}
				} catch (Throwable ex) {
					session.rollback();
					failed = failed ?: ex;
				}
			}
			if (failed != null) {
				throw failed;
			}
		};
		return ids;
	}

	/** Takes back the notices of the key from each recipient, held or published, e.g. when the task they are about is done. */
	static void withdraw(scriptAPI, String key, Collection<String> recipients) {
		String checkedKey = shortText(key);
		List<String> users = usersOf(recipients);
		if (!checkedKey || !users) {
			return;
		}
		withService(scriptAPI) { service ->
			def session = service.session;
			for (String user : users) {
				try {
					def root = session.getResource(userRoot(user));
					if (!root.exists()) {
						continue;
					}
					if (removeByKey(root, checkedKey) > 0) {
						session.commit();
					}
				} catch (Throwable ex) {
					session.rollback();
					throw ex;
				}
			}
		};
	}

	private static List<String> usersOf(Collection<String> recipients) {
		List<String> users = [];
		for (Object r : (recipients ?: [])) {
			String user = r as String;
			if (user && !users.contains(user)) {
				users.add(user);
			}
		}
		return users;
	}

	// --- the caller's own list (the resolvers) --------------------------------

	/**
	 * Keeps a notice for the caller, as an app of theirs asks: published now,
	 * or held until notice.at when that is still to come (at most a year
	 * ahead, at most MAX_HELD held). The notice is checked as any other is.
	 * Returns it as the list answers it; a held one with `at` its due time.
	 */
	static Map publishOwn(context, Map notice) {
		String user = callerOf(context);
		Map checked = check(notice);
		Date due = dueOf(notice.at);
		def api = scriptAPI(context);
		return withService(api) { service ->
			String id = record(api, service, user, checked, due);
			if (id == null) {
				throw new IllegalStateException("No notices are kept for ${user}.".toString());
			}
			def root = service.session.getResource(userRoot(user));
			return readRecord(service.getAttribute('JSON'), root.getResource(id));
		} as Map;
	}

	/** Takes back the caller's notices of the key, held or published. Returns whether there was any. */
	static boolean withdrawOwn(context, String key) {
		String checkedKey = shortText(key);
		if (!checkedKey) {
			return false;
		}
		return update(context) { root ->
			return removeByKey(root, checkedKey) > 0;
		};
	}

	/** The caller's notices, newest first, up to MAX_KEPT; held ones are not yet in the list. */
	static List<Map> list(context) {
		String user = callerOf(context);
		return withService(scriptAPI(context)) { service ->
			def session = service.session;
			def root = session.getResource(userRoot(user));
			if (!root.exists()) {
				return [];
			}
			List<Map> notices = [];
			for (String id : names(root).reverse()) {
				if (notices.size() >= MAX_KEPT) {
					break;
				}
				def file = root.getResource(id);
				if (isHeld(file)) {
					continue;
				}
				Map read = readRecord(service.getAttribute('JSON'), file);
				if (read != null) {
					notices.add(read);
				}
			}
			return notices;
		} as List<Map>;
	}

	/**
	 * The folder a client watches with nodeChanged to learn that the caller's
	 * list changed — on any desktop: a notice added, read, dismissed. Created
	 * when it is not there yet.
	 */
	static String watchPath(context) {
		String user = callerOf(context);
		def api = scriptAPI(context);
		withService(api) { service ->
			ensureRoot(api, service.session, user);
		};
		return userRoot(user);
	}

	/** Marks the caller's notice read. Returns whether there was one (a held notice is none yet). */
	static boolean markRead(context, String id) {
		return update(context) { root ->
			def file = root.getResource(checkId(id));
			if (!file.exists() || isHeld(file)) {
				return false;
			}
			if (!isRead(file)) {
				file.setProperty(READ_PROPERTY, true);
			}
			return true;
		};
	}

	/** Marks every notice of the caller read. Returns whether any was unread. */
	static boolean markAllRead(context) {
		return update(context) { root ->
			boolean changed = false;
			for (String id : names(root)) {
				def file = root.getResource(id);
				if (!isHeld(file) && !isRead(file)) {
					file.setProperty(READ_PROPERTY, true);
					changed = true;
				}
			}
			return changed;
		};
	}

	/** Dismisses the caller's notice. Returns whether there was one (a held notice is none yet). */
	static boolean remove(context, String id) {
		return update(context) { root ->
			def file = root.getResource(checkId(id));
			if (!file.exists() || isHeld(file)) {
				return false;
			}
			file.remove();
			return true;
		};
	}

	/**
	 * Dismisses every notice of the caller. Returns whether there was any.
	 * Held notices stay: the caller has not seen them yet, and the app that
	 * holds them takes them back by key.
	 */
	static boolean clear(context) {
		return update(context) { root ->
			List<String> ids = publishedNames(root);
			for (String id : ids) {
				root.getResource(id).remove();
			}
			return !ids.isEmpty();
		};
	}

	private static boolean update(context, Closure change) {
		String user = callerOf(context);
		return withService(scriptAPI(context)) { service ->
			def session = service.session;
			try {
				def root = session.getResource(userRoot(user));
				if (!root.exists()) {
					return false;
				}
				boolean changed = change.call(root) as boolean;
				if (changed) {
					session.commit();
				}
				return changed;
			} catch (Throwable ex) {
				session.rollback();
				throw ex;
			}
		} as boolean;
	}

	// --- releasing held notices (the route) ----------------------------------

	/**
	 * Publishes the held notices that have come due, as the notice service
	 * user: takes notice:due off, and the notice, whose id carries the due
	 * time, is in the list from then on, read as published at that time. A
	 * notice whose `until` has passed meanwhile is released all the same and
	 * stays unread; the desktop does not raise a toast for it.
	 *
	 * The release route (etc/eip/routes/webtop/notices.xml) calls this every
	 * minute on every node of a cluster. Releasing is the same wherever it
	 * runs and the id does not change, so a notice two nodes release at once
	 * is still one notice and one toast; a commit that loses to the other
	 * node is rolled back and the notice found released on the next pass.
	 *
	 * A pass releases at most MAX_RELEASED, the earliest due first; the rest
	 * wait for the next pass. The query finds the held notices the service
	 * user may read; the search index lags a commit by moments, so what
	 * decides is read from the files themselves. Returns what was done:
	 * released, failed (counts), error (the first failure) and more (whether
	 * due notices were left for the next pass).
	 */
	static Map releaseDue(scriptAPI) {
		return withService(scriptAPI) { service ->
			def session = service.session;
			Date now = new Date();
			def result = service.getAttribute('XPath').newBuilder().
					append("${HOMES}/*/${FOLDER}/*[@${DUE_PROPERTY} <= \$now] order by xs:dateTime(@${DUE_PROPERTY})".toString()).
					variable('now', now).
					build().offset(0L).limit(MAX_RELEASED as long).execute();
			List<String> paths = [];
			for (Object r : result.resources) {
				paths.add(r.path as String);
			}
			int released = 0;
			int failed = 0;
			String error = null;
			for (String path : paths) {
				try {
					if (release(session, path, now)) {
						released++;
					}
				} catch (Throwable ex) {
					session.rollback();
					failed++;
					error = error ?: "${path}: ${ex.message}".toString();
				}
			}
			return [released: released, failed: failed, error: error, more: result.hasMore()];
		} as Map;
	}

	/** Releases the held notice at the path when it is due. Returns whether it did. */
	private static boolean release(session, String path, Date now) {
		// The user comes from the path, as the folder is the user's list.
		def m = (path =~ /^\/home\/users\/([^\/]+)\/notices\/([0-9a-f]{20})$/);
		if (!m.matches()) {
			return false;
		}
		def file = session.getResource(path);
		if (!file.exists() || !isHeld(file)) {
			return false;
		}
		if (file.getProperty(DUE_PROPERTY).getDate().getTimeInMillis() > now.getTime()) {
			return false;
		}
		file.removeProperty(DUE_PROPERTY);
		trim(session.getResource(userRoot(m.group(1))), m.group(2));
		session.commit();
		return true;
	}

	// --- the records ----------------------------------------------------------

	/**
	 * Writes the notice for the user: replaces an earlier notice of the same
	 * key, held or published, and lets the oldest published go beyond
	 * MAX_KEPT. With a due time the notice is held until then, and refused
	 * when MAX_HELD are held already. Returns the id, or null when there is no
	 * such user. Two notices for one user may be written at the same time, so
	 * a commit that fails is tried again.
	 */
	private static String record(scriptAPI, service, String user, Map notice, Date due) {
		def session = service.session;
		String content = service.getAttribute('JSON').stringify(notice) as String;
		if (content.getBytes('UTF-8').length > MAX_JSON) {
			throw new IllegalArgumentException("The notice is too large (at most ${MAX_JSON} bytes).".toString());
		}
		for (int attempt = 0; ; attempt++) {
			try {
				def root = ensureRoot(scriptAPI, session, user);
				if (root == null) {
					return null;
				}
				String key = notice.key as String;
				if (key) {
					removeByKey(root, key);
				}
				if (due != null && heldCount(root) >= MAX_HELD) {
					throw new IllegalArgumentException("Too many notices are scheduled (at most ${MAX_HELD}).".toString());
				}
				// A held notice is named for the time it is due, so that it reads as
				// published then and sorts among the others by that time.
				String id = newId((due != null) ? due.getTime() : System.currentTimeMillis());
				def file = root.getResource(id);
				file.createFile();
				file.write(content);
				file.setContentType(TYPE);
				file.setContentEncoding('UTF-8');
				file.setProperty(READ_PROPERTY, false);
				if (key) {
					file.setProperty(KEY_PROPERTY, key);
				}
				if (notice.app) {
					file.setProperty(APP_PROPERTY, notice.app as String);
				}
				if (due != null) {
					file.setProperty(DUE_PROPERTY, due);
				} else {
					trim(root, id);
				}
				session.commit();
				return id;
			} catch (IllegalArgumentException ex) {
				session.rollback();
				throw ex;
			} catch (Throwable ex) {
				session.rollback();
				if (attempt >= 2) {
					throw ex;
				}
			}
		}
	}

	/** Lets the oldest published notices go beyond MAX_KEPT, all but the one of the id. Returns how many went. */
	private static int trim(root, String keep) {
		List<String> ids = publishedNames(root);
		int over = ids.size() - MAX_KEPT;
		int removed = 0;
		for (int i = 0; i < ids.size() && removed < over; i++) {
			if (ids[i] != keep) {
				root.getResource(ids[i]).remove();
				removed++;
			}
		}
		return removed;
	}

	private static int heldCount(root) {
		int held = 0;
		for (String id : names(root)) {
			if (isHeld(root.getResource(id))) {
				held++;
			}
		}
		return held;
	}

	/** Removes the records of the key under the root; returns how many. */
	private static int removeByKey(root, String key) {
		int removed = 0;
		for (String id : names(root)) {
			def file = root.getResource(id);
			if (file.hasProperty(KEY_PROPERTY) && file.getProperty(KEY_PROPERTY).getString() == key) {
				file.remove();
				removed++;
			}
		}
		return removed;
	}

	/** The record as the resolvers answer it, or null for a file that is no notice. */
	private static Map readRecord(json, file) {
		Map notice;
		try {
			notice = json.parse(file.getContent() as String) as Map;
		} catch (Throwable ignore) {
			return null;
		}
		if (!(notice?.title)) {
			return null;
		}
		String id = file.name as String;
		return [
			id: id,
			title: notice.title,
			body: notice.body,
			app: notice.app,
			icon: notice.icon,
			options: notice.options,
			context: notice.context,
			key: notice.key,
			actions: notice.actions,
			until: untilOf(notice.until),
			persistent: notice.persistent == true,
			sound: notice.sound,
			read: isRead(file),
			at: timeOf(id),
		];
	}

	private static boolean isRead(file) {
		return file.hasProperty(READ_PROPERTY) && file.getProperty(READ_PROPERTY).getBoolean();
	}

	/** Whether the record is held for a later time, and so no part of the list yet. */
	private static boolean isHeld(file) {
		return file.hasProperty(DUE_PROPERTY);
	}

	/**
	 * The user's folder, as the service session sees it; null when there is no
	 * such user, for whom nothing is kept. Created the first time, as the user
	 * — only the user may write the home — and granted to the service group,
	 * which writes it from then on. The owner's session commits the folder on
	 * its own, so the service session has nothing pending when this returns.
	 */
	private static Object ensureRoot(scriptAPI, session, String user) {
		def root = session.getResource(userRoot(user));
		if (root.exists()) {
			return root;
		}
		if (!isUser(session, user)) {
			return null;
		}
		Principal group = findPrincipal(session, SERVICE_GROUP);
		if (group == null) {
			throw new IllegalStateException("The group ${SERVICE_GROUP} is not provisioned (provisioning/notices.yml).".toString());
		}
		def owner = scriptAPI.createUserContext(user);
		try {
			def ownerSession = owner.session;
			try {
				def folder = ownerSession.getResource(userRoot(user));
				if (!folder.exists()) {
					folder.createFolder();
					def acl = folder.getAccessControlList();
					acl.addAccessControlEntry(group, true, ALL_PRIVILEGES);
					folder.setAccessControlList(acl);
					ownerSession.commit();
				}
			} catch (Throwable ex) {
				ownerSession.rollback();
				throw ex;
			}
		} finally {
			owner.close();
		}
		root = session.getResource(userRoot(user));
		if (!root.exists()) {
			throw new IllegalStateException("The folder ${userRoot(user)} was created but the service user cannot read it.".toString());
		}
		return root;
	}

	/** The names of the records under the root, oldest first (an id sorts by the time it was written). */
	private static List<String> names(root) {
		List<String> l = [];
		def children = root.list();
		while (children.hasNext()) {
			def r = children.next();
			if (!r.isCollection()) {
				l.add(r.name as String);
			}
		}
		return l.sort();
	}

	/** The names of the published records under the root, oldest first. */
	private static List<String> publishedNames(root) {
		List<String> l = [];
		for (String id : names(root)) {
			if (!isHeld(root.getResource(id))) {
				l.add(id);
			}
		}
		return l;
	}

	// --- the shape of a notice ------------------------------------------------

	/**
	 * The notice as it is kept: a title is required; the rest is taken when
	 * well-formed and dropped otherwise, as the Webtop does with a notice it
	 * receives (webtop/src/webtop/lib/notifications.ts).
	 */
	static Map check(Map notice) {
		if (!(notice instanceof Map)) {
			throw new IllegalArgumentException('A notice is a map.');
		}
		Object title = text(notice.title);
		if (title == null) {
			throw new IllegalArgumentException('A notice needs a title.');
		}
		Map checked = [title: title];
		Object body = text(notice.body);
		if (body != null) {
			checked.body = body;
		}
		String app = shortText(notice.app);
		if (app && app ==~ /[A-Za-z0-9_.\-]+/) {
			checked.app = app;
		}
		String icon = shortText(notice.icon);
		if (icon && icon ==~ /bi-[a-z0-9\-]+/) {
			checked.icon = icon;
		}
		if (notice.options instanceof Map) {
			checked.options = notice.options;
		}
		String context = shortText(notice.context);
		if (context) {
			checked.context = context;
		}
		String key = shortText(notice.key);
		if (key) {
			checked.key = key;
		}
		List<Map> actions = actions(notice.actions);
		if (actions) {
			checked.actions = actions;
		}
		String until = instant(notice.until);
		if (until) {
			checked.until = until;
		}
		if (notice.persistent == true) {
			checked.persistent = true;
		}
		String sound = shortText(notice.sound);
		if (sound in SOUNDS) {
			checked.sound = sound;
		}
		return checked;
	}

	/**
	 * The buttons of a notice, at most MAX_ACTIONS: each a label (text or a
	 * message reference), the launch options its click opens the app with,
	 * and a style (primary, danger) or none. Malformed ones are dropped.
	 */
	private static List<Map> actions(Object value) {
		if (!(value instanceof List)) {
			return [];
		}
		List<Map> actions = [];
		for (Object item : (value as List)) {
			if (!(item instanceof Map) || actions.size() >= MAX_ACTIONS) {
				continue;
			}
			Object label = text(item.label);
			if (label == null) {
				continue;
			}
			Map action = [label: label, options: (item.options instanceof Map) ? item.options : [:]];
			String style = shortText(item.style);
			if (style in ACTION_STYLES) {
				action.style = style;
			}
			actions.add(action);
		}
		return actions;
	}

	/** A point in time as ISO 8601 (UTC): from a Date, epoch milliseconds or an ISO 8601 text; null for anything else. */
	private static String instant(Object value) {
		try {
			if (value instanceof Date) {
				return (value as Date).toInstant().toString();
			}
			if (value instanceof Number) {
				return java.time.Instant.ofEpochMilli((value as Number).longValue()).toString();
			}
			if (value instanceof CharSequence && value) {
				return java.time.OffsetDateTime.parse(value.toString()).toInstant().toString();
			}
		} catch (Throwable ignore) {
			// Not a point in time: dropped.
		}
		return null;
	}

	/**
	 * The time a notice is to be held until (notice.at), or null to publish it
	 * now: when there is none or it has come. Refused when it is no point in
	 * time or further ahead than MAX_AHEAD_YEARS.
	 */
	private static Date dueOf(Object value) {
		if (value == null || (value instanceof CharSequence && !value)) {
			return null;
		}
		String at = instant(value);
		if (at == null) {
			throw new IllegalArgumentException("Invalid time: ${value}".toString());
		}
		java.time.Instant due = java.time.Instant.parse(at);
		java.time.Instant now = java.time.Instant.now();
		if (!due.isAfter(now)) {
			return null;
		}
		if (due.isAfter(now.atOffset(java.time.ZoneOffset.UTC).plusYears(MAX_AHEAD_YEARS).toInstant())) {
			throw new IllegalArgumentException("A notice can be scheduled at most ${MAX_AHEAD_YEARS} year ahead.".toString());
		}
		return Date.from(due);
	}

	/** A text of a notice: a string, or a message reference { id, params, fallback }; null for anything else. */
	private static Object text(Object value) {
		if (value instanceof CharSequence) {
			String s = value.toString();
			return s.length() > MAX_TEXT ? s.substring(0, MAX_TEXT) : s;
		}
		if (value instanceof Map && value.id instanceof CharSequence && value.id) {
			Map ref = [id: value.id.toString()];
			if (value.params instanceof Map) {
				ref.params = value.params;
			}
			if (value.fallback instanceof CharSequence) {
				ref.fallback = value.fallback.toString();
			}
			return ref;
		}
		return null;
	}

	private static String shortText(Object value) {
		if (!(value instanceof CharSequence)) {
			return null;
		}
		String s = value.toString();
		return (s && s.length() <= MAX_SHORT) ? s : null;
	}

	// --- where and who ----------------------------------------------------------

	/** A user id as the name of a node: anything but what a JCR name cannot hold. */
	static String checkUserId(String user) {
		if (!user || user.length() > 255 || user == '.' || user == '..' || user =~ /[\/:\[\]|*\p{Cntrl}]/) {
			throw new IllegalArgumentException("Invalid user id: ${user}".toString());
		}
		return user;
	}

	/** The user's list: a folder of the user's home. */
	static String userRoot(String user) {
		return "${HOMES}/${checkUserId(user)}/${FOLDER}".toString();
	}

	static String checkId(String id) {
		if (!(id ==~ /[0-9a-f]{20}/)) {
			throw new IllegalArgumentException("Invalid notice id: ${id}".toString());
		}
		return id;
	}

	/** The id of a notice written now: the time, then random digits, so ids sort in the order they were written. */
	static String newId() {
		return newId(System.currentTimeMillis());
	}

	/** The id of a notice published at the time (epoch milliseconds): the time, then random digits. */
	static String newId(long time) {
		StringBuilder buf = new StringBuilder(String.format('%012x', time));
		while (buf.length() < 20) {
			buf.append(Integer.toHexString(RANDOM.nextInt(16)));
		}
		return buf.toString();
	}

	static Date timeOf(String id) {
		return new Date(Long.parseLong(id.substring(0, 12), 16));
	}

	/** The `until` of a kept notice (ISO 8601) as a date; null when there is none or it cannot be read. */
	private static Date untilOf(Object value) {
		try {
			return (value instanceof CharSequence && value) ? Date.from(java.time.Instant.parse(value.toString())) : null;
		} catch (Throwable ignore) {
			return null;
		}
	}

	private static String callerOf(context) {
		def session = context.session;
		if (session.isAnonymous()) {
			throw new IllegalStateException('Sign in to read your notifications.');
		}
		return session.userID as String;
	}

	private static Object scriptAPI(context) {
		return context.getAttribute('ScriptAPI');
	}

	/**
	 * Runs the closure with the script context of the notice service user: its
	 * session, and the bindings (JSON, which groovy.json cannot replace here).
	 */
	static Object withService(scriptAPI, Closure closure) {
		def service = scriptAPI.createServiceUserContext(SERVICE_USER);
		try {
			return closure.call(service);
		} finally {
			service.close();
		}
	}

	private static Principal findPrincipal(session, String name) {
		try {
			return session.principalProvider.getPrincipal(name);
		} catch (Throwable ignore) {
			return null;
		}
	}

	/** Whether there is a user of that id — a group has no home, and no notices. */
	private static boolean isUser(session, String name) {
		try {
			return session.userManager.getUser(name) != null;
		} catch (Throwable ignore) {
			return false;
		}
	}

}
