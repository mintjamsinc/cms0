/**
 * Content Management GraphQL Queries and Mutations
 */

// =============================================================================
// Fragments
// =============================================================================

export const NODE_BASIC_FIELDS = `
  fragment NodeBasicFields on Node {
    path
    name
    nodeType
    id
    uuid
    mimeType
    size
    hasChildren
    modified
    modifiedBy
    modifiedByDisplayName
  }
`;

export const NODE_FULL_FIELDS = `
  fragment NodeFullFields on Node {
    path
    name
    nodeType
    id
    uuid
    created
    createdBy
    createdByDisplayName
    modified
    modifiedBy
    modifiedByDisplayName
    mimeType
    size
    encoding
    downloadUrl
    hasChildren
    isLocked
    lockInfo {
      lockOwner
      lockOwnerDisplayName
      isDeep
      isSessionScoped
      isLockOwningSession
      isLockOwner
    }
  }
`;

export const PROPERTY_VALUE_FIELDS = `
  fragment PropertyValueFields on PropertyValue {
    __typename
    ... on StringPropertyValue { type value }
    ... on StringPropertyValueArray { type values }
    ... on LongPropertyValue { type value }
    ... on LongPropertyValueArray { type values }
    ... on DoublePropertyValue { type value }
    ... on DoublePropertyValueArray { type values }
    ... on DecimalPropertyValue { type value }
    ... on DecimalPropertyValueArray { type values }
    ... on BooleanPropertyValue { type value }
    ... on BooleanPropertyValueArray { type values }
    ... on DatePropertyValue { type value }
    ... on DatePropertyValueArray { type values }
    ... on BinaryPropertyValue { type value mimeType size }
    ... on BinaryPropertyValueArray { type mimeTypes sizes }
    ... on NamePropertyValue { type value }
    ... on NamePropertyValueArray { type values }
    ... on PathPropertyValue { type value }
    ... on PathPropertyValueArray { type values }
    ... on ReferencePropertyValue { type value path }
    ... on ReferencePropertyValueArray { type values paths }
    ... on WeakreferencePropertyValue { type value path }
    ... on WeakreferencePropertyValueArray { type values paths }
    ... on UriPropertyValue { type value }
    ... on UriPropertyValueArray { type values }
  }
`;

// =============================================================================
// Queries
// =============================================================================

/**
 * Node selection backing every list view. Any connection whose nodes are
 * rendered as list items must select these fields: the list contract
 * (nodeToInspectorTarget) reads them all, and a partial selection silently
 * degrades to defaults rather than failing — a missing downloadUrl disables
 * Download, missing lock/version flags misreport the context menu. Keeping the
 * selection in one place is what stops folder listings and query results from
 * drifting apart.
 */
const LIST_NODE_FIELDS = `
            path
            name
            nodeType
            id
            uuid
            mimeType
            size
            hasChildren
            created
            createdBy
            createdByDisplayName
            modified
            modifiedBy
            modifiedByDisplayName
            downloadUrl
            isLocked
            lockInfo {
              lockOwner
              lockOwnerDisplayName
              isDeep
              isSessionScoped
              isLockOwningSession
              isLockOwner
            }
            isVersionable
            isCheckedOut
            baseVersionName
            properties {
              name
              propertyValue {
                __typename
                ... on StringPropertyValue { type value }
                ... on StringPropertyValueArray { type values }
                ... on LongPropertyValue { type value }
              }
            }`;

/**
 * Shared edges/pageInfo selection of the children connection, used by both
 * LIST_CHILDREN (with totalCount) and LIST_CHILDREN_PAGE (without).
 */
const CHILDREN_CONNECTION_FIELDS = `
        edges {
          node {
${LIST_NODE_FIELDS}
          }
          cursor
        }
        pageInfo {
          hasNextPage
          hasPreviousPage
          startCursor
          endCursor
        }`;

export const CONTENT_QUERIES = {
  /** Get a single node by path */
  GET_NODE: `
    query GetNode($path: String!) {
      node(path: $path) {
        path
        name
        nodeType
        id
        uuid
        created
        createdBy
        createdByDisplayName
        modified
        modifiedBy
        modifiedByDisplayName
        mimeType
        size
        encoding
        downloadUrl
        scriptable
        webRender {
          templated
          fromDescriptor
          source
          outputs
          documentRoot
        }
        dataset {
          id
          path
          label
          description
          managed
          view
          properties {
            key
            name
            label
            description
            type
            multiple
            required
            print
            defaultValues
            choices { value label color }
          }
        }
        hasChildren
        isLocked
        lockInfo {
          lockOwner
          lockOwnerDisplayName
          isDeep
          isSessionScoped
          isLockOwningSession
          isLockOwner
        }
        isVersionable
        isCheckedOut
        baseVersionName
        properties {
          name
          propertyValue {
            __typename
            ... on StringPropertyValue { type value }
            ... on StringPropertyValueArray { type values }
            ... on LongPropertyValue { type value }
            ... on LongPropertyValueArray { type values }
            ... on DoublePropertyValue { type value }
            ... on DoublePropertyValueArray { type values }
            ... on DecimalPropertyValue { type value }
            ... on DecimalPropertyValueArray { type values }
            ... on BooleanPropertyValue { type value }
            ... on BooleanPropertyValueArray { type values }
            ... on DatePropertyValue { type value }
            ... on DatePropertyValueArray { type values }
            ... on BinaryPropertyValue { type value mimeType size }
            ... on BinaryPropertyValueArray { type mimeTypes sizes }
            ... on NamePropertyValue { type value }
            ... on NamePropertyValueArray { type values }
            ... on PathPropertyValue { type value }
            ... on PathPropertyValueArray { type values }
            ... on ReferencePropertyValue { type value path }
            ... on ReferencePropertyValueArray { type values paths }
            ... on WeakreferencePropertyValue { type value path }
            ... on WeakreferencePropertyValueArray { type values paths }
            ... on UriPropertyValue { type value }
            ... on UriPropertyValueArray { type values }
          }
        }
      }
    }
  `,

  /** List children of a node */
  LIST_CHILDREN: `
    query ListChildren($path: String!, $first: Int, $after: String) {
      children(path: $path, first: $first, after: $after) {
        ${CHILDREN_CONNECTION_FIELDS}
        totalCount
      }
    }
  `,

  /**
   * Page variant of LIST_CHILDREN without totalCount: the server only runs
   * the child COUNT when the field is selected, so an auto-pagination loop
   * (which never reads the total) skips one COUNT statement per page.
   */
  LIST_CHILDREN_PAGE: `
    query ListChildrenPage($path: String!, $first: Int, $after: String) {
      children(path: $path, first: $first, after: $after) {
        ${CHILDREN_CONNECTION_FIELDS}
      }
    }
  `,

  /**
   * The folders of a folder, with whether the caller may create something in
   * each, for the folder picker. Files come back too (the server does not
   * filter by type); the caller drops them.
   */
  LIST_FOLDERS_PAGE: `
    query ListFoldersPage($path: String!, $first: Int, $after: String) {
      children(path: $path, first: $first, after: $after) {
        edges {
          node {
            path
            name
            nodeType
            mimeType
            hasChildren
            permissions {
              addChildren
            }
          }
        }
        pageInfo {
          hasNextPage
          endCursor
        }
      }
    }
  `,

  /** The caller's privileges on one node */
  GET_NODE_PERMISSIONS: `
    query GetNodePermissions($path: String!) {
      node(path: $path) {
        path
        permissions {
          read
          write
          addChildren
          remove
          lock
          manageVersions
          readAccessControl
          modifyAccessControl
        }
      }
    }
  `,

  /** Get references to a node */
  GET_REFERENCES: `
    query GetReferences($path: String!, $first: Int, $after: String) {
      references(path: $path, first: $first, after: $after) {
        edges {
          node {
            path
            name
            nodeType
          }
          cursor
        }
        pageInfo {
          hasNextPage
          endCursor
        }
        totalCount
      }
    }
  `,

  /** Full-text search */
  SEARCH: `
    query Search($text: String!, $path: String, $first: Int, $after: String) {
      search(text: $text, path: $path, first: $first, after: $after) {
        edges {
          node {
            path
            name
            nodeType
            mimeType
            size
            modified
            modifiedBy
            score
          }
          cursor
        }
        pageInfo {
          hasNextPage
          hasPreviousPage
          startCursor
          endCursor
        }
        totalCount
      }
    }
  `,

  /**
   * Execute XPath query. Results are rendered as list items by the Content
   * Browser, so this selects the full list node fields — the same contract as
   * a folder listing.
   */
  XPATH: `
    query XPath($query: String!, $first: Int, $after: String) {
      xpath(query: $query, first: $first, after: $after) {
        edges {
          node {
${LIST_NODE_FIELDS}
          }
          cursor
        }
        pageInfo {
          hasNextPage
          endCursor
        }
        totalCount
      }
    }
  `,

  /**
   * The facet counts of an XPath statement's `facet accumulate` clause, with no
   * node fetched (first: 0). A dimension is named as the statement wrote it
   * (`jcr:mimeType`, `mi:tags`, ...), and the counts cover only the nodes the
   * caller may read.
   */
  XPATH_FACETS: `
    query XPathFacets($query: String!) {
      xpath(query: $query, first: 0) {
        totalCount
        facets {
          dimension
          entries {
            label
            count
            number
          }
        }
      }
    }
  `,

  /** Execute XPath query with properties */
  XPATH_WITH_PROPERTIES: `
    query XPathWithProperties($query: String!, $first: Int, $after: String) {
      xpath(query: $query, first: $first, after: $after) {
        edges {
          node {
            path
            name
            nodeType
            id
            uuid
            properties {
              name
              propertyValue {
                __typename
                ... on StringPropertyValue { type value }
                ... on StringPropertyValueArray { type values }
                ... on LongPropertyValue { type value }
                ... on LongPropertyValueArray { type values }
                ... on DoublePropertyValue { type value }
                ... on DoublePropertyValueArray { type values }
                ... on DecimalPropertyValue { type value }
                ... on DecimalPropertyValueArray { type values }
                ... on BooleanPropertyValue { type value }
                ... on BooleanPropertyValueArray { type values }
                ... on DatePropertyValue { type value }
                ... on DatePropertyValueArray { type values }
                ... on NamePropertyValue { type value }
                ... on NamePropertyValueArray { type values }
                ... on PathPropertyValue { type value }
                ... on PathPropertyValueArray { type values }
                ... on ReferencePropertyValue { type value path }
                ... on ReferencePropertyValueArray { type values paths }
                ... on WeakreferencePropertyValue { type value path }
                ... on WeakreferencePropertyValueArray { type values paths }
                ... on UriPropertyValue { type value }
                ... on UriPropertyValueArray { type values }
              }
            }
          }
          cursor
        }
        pageInfo {
          hasNextPage
          endCursor
        }
        totalCount
      }
    }
  `,

  /** Execute JCR query (SQL2, XPath, SQL) */
  QUERY: `
    query Query($statement: String!, $language: String, $first: Int, $after: String) {
      query(statement: $statement, language: $language, first: $first, after: $after) {
        edges {
          node {
            path
            name
            nodeType
            mimeType
            size
            modified
            modifiedBy
          }
          cursor
        }
        pageInfo {
          hasNextPage
          endCursor
        }
        totalCount
      }
    }
  `,

  /** Get access control list */
  GET_ACCESS_CONTROL: `
    query GetAccessControl($path: String!) {
      accessControl(path: $path) {
        entries {
          principal {
            id
            displayName
            isGroup
            isRole
          }
          privileges
          allow
        }
      }
    }
  `,

  /** Get effective access control list (hierarchical: current path + ancestors) */
  GET_EFFECTIVE_ACCESS_CONTROL: `
    query GetEffectiveAccessControl($path: String!) {
      effectiveAccessControl(path: $path) {
        path
        entries {
          principal {
            id
            displayName
            isGroup
            isRole
          }
          privileges
          allow
        }
      }
    }
  `,

  /** Search principals (users, groups and roles) */
  SEARCH_PRINCIPALS: `
    query SearchPrincipals($keyword: String!, $offset: Int, $limit: Int) {
      searchPrincipals(keyword: $keyword, offset: $offset, limit: $limit) {
        identifier
        isGroup
        isRole
        isService
        displayName
      }
    }
  `,

  /** Get version history */
  GET_VERSION_HISTORY: `
    query GetVersionHistory($path: String!) {
      versionHistory(path: $path) {
        edges {
          node {
            name
            created
            createdBy
            createdByDisplayName
            predecessors
            successors
            frozenNodePath
            labels
          }
          cursor
        }
        pageInfo {
          hasNextPage
          hasPreviousPage
          startCursor
          endCursor
        }
        totalCount
        baseVersion {
          name
          created
        }
        versionableUuid
      }
    }
  `,

  /**
   * One-shot snapshot of an async job's persisted progress record — the
   * poll-side complement of the jobProgress(jobId) subscription. Selection
   * mirrors the subscription's (event-hub SELECTIONS.job). Null when no job
   * record exists for the id.
   */
  JOB_PROGRESS: `
    query JobProgress($jobId: String!) {
      jobProgress(jobId: $jobId) {
        jobId
        status
        itemsTotal
        itemsProcessed
        itemsDeleted
        itemsArchived
        itemsImported
        itemsNew
        itemsOverwritten
        itemsSkipped
        itemsError
        errorSamples
        dryRunHasErrors
        dryRunNodeCount
        dryRunBinaryCount
        dryRunDetail
        currentPath
        errorMessage
        phase
        targetWorkspace
        downloadUrl
        resultDetail
        timestamp
      }
    }
  `,
} as const;

// =============================================================================
// Mutations
// =============================================================================

export const CONTENT_MUTATIONS = {
  /** Create a new folder */
  CREATE_FOLDER: `
    mutation CreateFolder($input: CreateFolderInput!) {
      createFolder(input: $input) {
        path
        name
        nodeType
        created
        createdBy
      }
    }
  `,

  /** Create a new file */
  CREATE_FILE: `
    mutation CreateFile($input: CreateFileInput!) {
      createFile(input: $input) {
        path
        name
        nodeType
        mimeType
        size
        created
        createdBy
      }
    }
  `,

  /** Delete a node */
  DELETE_NODE: `
    mutation DeleteNode($input: DeleteNodeInput!) {
      deleteNode(input: $input)
    }
  `,

  /**
   * Async deletion job — step 1.
   * Allocates a job record; returns its id so subsequent appends can target it.
   */
  INIT_DELETE_NODES: `
    mutation InitDeleteNodes($input: InitDeleteNodesInput!) {
      initDeleteNodes(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async deletion job — step 2 (repeatable, max 100 paths per call).
   * Body of the job record is appended; rejected if the job has already started.
   */
  APPEND_DELETE_NODES: `
    mutation AppendDeleteNodes($input: AppendDeleteNodesInput!) {
      appendDeleteNodes(input: $input) {
        jobId
        status
        itemsAccepted
      }
    }
  `,

  /**
   * Async deletion job — step 3.
   * Hands the job to the background worker. Progress is then delivered
   * via the jobProgress(jobId) GraphQL subscription.
   */
  START_DELETE_NODES: `
    mutation StartDeleteNodes($input: StartDeleteNodesInput!) {
      startDeleteNodes(input: $input) {
        jobId
        status
        itemsTotal
      }
    }
  `,

  /**
   * Async deletion job — abort.
   * Signals the worker to stop at its next safe point (between leaves).
   * Already-deleted items remain deleted.
   */
  ABORT_DELETE_NODES: `
    mutation AbortDeleteNodes($input: AbortDeleteNodesInput!) {
      abortDeleteNodes(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async ZIP-archive download job — step 1.
   * Allocates a job record; returns its id so subsequent appends can target it.
   */
  INIT_DOWNLOAD_ARCHIVE: `
    mutation InitDownloadArchive($input: InitDownloadArchiveInput!) {
      initDownloadArchive(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async ZIP-archive download job — step 2 (repeatable, max 100 paths per call).
   * Appends the top-level items to bundle; rejected if the job has already started.
   */
  APPEND_DOWNLOAD_ARCHIVE: `
    mutation AppendDownloadArchive($input: AppendDownloadArchiveInput!) {
      appendDownloadArchive(input: $input) {
        jobId
        status
        itemsAccepted
      }
    }
  `,

  /**
   * Async ZIP-archive download job — step 3.
   * Records the archive file name and hands the job to the background worker.
   * Progress (and the terminal downloadUrl) arrive via the jobProgress(jobId)
   * GraphQL subscription.
   */
  START_DOWNLOAD_ARCHIVE: `
    mutation StartDownloadArchive($input: StartDownloadArchiveInput!) {
      startDownloadArchive(input: $input) {
        jobId
        status
        itemsTotal
      }
    }
  `,

  /**
   * Async ZIP-archive download job — abort.
   * Signals the worker to stop at its next safe point (between files).
   */
  ABORT_DOWNLOAD_ARCHIVE: `
    mutation AbortDownloadArchive($input: AbortDownloadArchiveInput!) {
      abortDownloadArchive(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async archive import job — step 1.
   * Allocates a job record; returns its id. The archive ZIP is uploaded
   * separately via the multipart-upload mutations before the job is started.
   */
  INIT_IMPORT_ARCHIVE: `
    mutation InitImportArchive($input: InitImportArchiveInput!) {
      initImportArchive(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async archive import job — step 2.
   * Records the import options (destination, identity, conflict/collision
   * policy, dry run) and hands the job to the background worker. Progress
   * arrives via the jobProgress(jobId) subscription.
   */
  START_IMPORT_ARCHIVE: `
    mutation StartImportArchive($input: StartImportArchiveInput!) {
      startImportArchive(input: $input) {
        jobId
        status
      }
    }
  `,

  /**
   * Async archive import job — abort.
   * Signals the worker to stop at its next safe point (between nodes).
   */
  ABORT_IMPORT_ARCHIVE: `
    mutation AbortImportArchive($input: AbortImportArchiveInput!) {
      abortImportArchive(input: $input) {
        jobId
        status
      }
    }
  `,

  /** Rename a node */
  RENAME_NODE: `
    mutation RenameNode($input: RenameNodeInput!) {
      renameNode(input: $input) {
        path
        name
        nodeType
        modified
        modifiedBy
      }
    }
  `,

  /** Move a node to a different parent directory */
  MOVE_NODE: `
    mutation MoveNode($input: MoveNodeInput!) {
      moveNode(input: $input) {
        path
        name
        nodeType
        modified
        modifiedBy
      }
    }
  `,

  /** Copy a node to a different parent directory (deep copy) */
  COPY_NODE: `
    mutation CopyNode($input: CopyNodeInput!) {
      copyNode(input: $input) {
        path
        name
        nodeType
        modified
        modifiedBy
      }
    }
  `,

  /** Lock a node */
  LOCK_NODE: `
    mutation LockNode($input: LockNodeInput!) {
      lockNode(input: $input) {
        path
        isLocked
        lockInfo {
          lockOwner
          lockOwnerDisplayName
          isDeep
          isSessionScoped
          isLockOwningSession
          isLockOwner
        }
      }
    }
  `,

  /** Unlock a node */
  UNLOCK_NODE: `
    mutation UnlockNode($input: UnlockNodeInput!) {
      unlockNode(input: $input)
    }
  `,

  /** Set properties on a node */
  SET_PROPERTIES: `
    mutation SetProperties($input: SetPropertiesInput!) {
      setProperties(input: $input) {
        node {
          path
          modified
          modifiedBy
          properties {
            name
            propertyValue {
              __typename
              ... on StringPropertyValue { type value }
              ... on StringPropertyValueArray { type values }
              ... on LongPropertyValue { type value }
              ... on LongPropertyValueArray { type values }
              ... on DoublePropertyValue { type value }
              ... on DoublePropertyValueArray { type values }
              ... on DecimalPropertyValue { type value }
              ... on DecimalPropertyValueArray { type values }
              ... on BooleanPropertyValue { type value }
              ... on BooleanPropertyValueArray { type values }
              ... on DatePropertyValue { type value }
              ... on DatePropertyValueArray { type values }
              ... on BinaryPropertyValue { type value mimeType size }
              ... on BinaryPropertyValueArray { type mimeTypes sizes }
              ... on NamePropertyValue { type value }
              ... on NamePropertyValueArray { type values }
              ... on PathPropertyValue { type value }
              ... on PathPropertyValueArray { type values }
              ... on ReferencePropertyValue { type value path }
              ... on ReferencePropertyValueArray { type values paths }
              ... on WeakreferencePropertyValue { type value path }
              ... on WeakreferencePropertyValueArray { type values paths }
              ... on UriPropertyValue { type value }
              ... on UriPropertyValueArray { type values }
            }
          }
        }
        errors {
          propertyName
          message
        }
      }
    }
  `,

  /** Add a mixin type */
  ADD_MIXIN: `
    mutation AddMixin($input: AddMixinInput!) {
      addMixin(input: $input) {
        path
        nodeType
        id
        uuid
      }
    }
  `,

  /** Delete a mixin type */
  DELETE_MIXIN: `
    mutation DeleteMixin($input: DeleteMixinInput!) {
      deleteMixin(input: $input) {
        path
        nodeType
        id
        uuid
      }
    }
  `,

  /** Set access control */
  SET_ACCESS_CONTROL: `
    mutation SetAccessControl($input: SetAccessControlInput!) {
      setAccessControl(input: $input) {
        entries {
          principal
          privileges
          allow
        }
      }
    }
  `,

  /** Delete access control entry */
  DELETE_ACCESS_CONTROL: `
    mutation DeleteAccessControl($input: DeleteAccessControlInput!) {
      deleteAccessControl(input: $input)
    }
  `,

  /** Check in a versionable node */
  CHECKIN: `
    mutation Checkin($input: CheckinInput!) {
      checkin(input: $input) {
        name
        created
      }
    }
  `,

  /** Check out a versionable node */
  CHECKOUT: `
    mutation Checkout($input: CheckoutInput!) {
      checkout(input: $input)
    }
  `,

  /** Restore a version */
  RESTORE_VERSION: `
    mutation RestoreVersion($input: RestoreVersionInput!) {
      restoreVersion(input: $input) {
        path
        modified
        modifiedBy
      }
    }
  `,

  /** Attach a label to a version (move: take it from the version holding it) */
  ADD_VERSION_LABEL: `
    mutation AddVersionLabel($input: AddVersionLabelInput!) {
      addVersionLabel(input: $input)
    }
  `,

  /** Remove a label from a node's version history */
  REMOVE_VERSION_LABEL: `
    mutation RemoveVersionLabel($input: RemoveVersionLabelInput!) {
      removeVersionLabel(input: $input)
    }
  `,

  /** Add version control to a node */
  ADD_VERSION_CONTROL: `
    mutation AddVersionControl($input: AddVersionControlInput!) {
      addVersionControl(input: $input) {
        path
        nodeType
        id
        uuid
      }
    }
  `,

  /** Cancel checkout (uncheckout) */
  UNCHECKOUT: `
    mutation Uncheckout($input: UncheckoutInput!) {
      uncheckout(input: $input)
    }
  `,

  /** Create checkpoint (version while keeping checked out) */
  CHECKPOINT: `
    mutation Checkpoint($input: CheckpointInput!) {
      checkpoint(input: $input) {
        name
        created
      }
    }
  `,

  /** Initiate a multipart upload */
  INITIATE_MULTIPART_UPLOAD: `
    mutation InitiateMultipartUpload($input: InitiateMultipartUploadInput) {
      initiateMultipartUpload(input: $input) {
        uploadId
        totalSize
        chunkSize
      }
    }
  `,

  /** Append chunk to multipart upload */
  APPEND_MULTIPART_UPLOAD_CHUNK: `
    mutation AppendMultipartUploadChunk($input: AppendMultipartUploadChunkInput!) {
      appendMultipartUploadChunk(input: $input) {
        uploadId
        totalSize
        chunkSize
      }
    }
  `,

  /** Complete multipart upload and create file */
  COMPLETE_MULTIPART_UPLOAD: `
    mutation CompleteMultipartUpload($input: CompleteMultipartUploadInput!) {
      completeMultipartUpload(input: $input) {
        path
        name
        nodeType
        mimeType
        size
        created
        createdBy
      }
    }
  `,

  /** Abort multipart upload */
  ABORT_MULTIPART_UPLOAD: `
    mutation AbortMultipartUpload($input: AbortMultipartUploadInput!) {
      abortMultipartUpload(input: $input)
    }
  `,
} as const;

/** GET_NODE with the node named by its identifier: the same fields, so both answers are one shape. */
export const GET_NODE_BY_ID_QUERY = CONTENT_QUERIES.GET_NODE
  .replace('query GetNode($path: String!)', 'query GetNodeById($id: String!)')
  .replace('node(path: $path)', 'nodeById(id: $id)');
