# Search facets

How a query counts its result set, and what the counts are named. This note
is about the plain count facets and the two ways of reading them; the
statistical aggregations (`sum`, `avg`, `percentile`, ...) are in
[search-facet-statistics.md](search-facet-statistics.md). How a statement
writes values, types and `order by` is in
[search-queries.md](search-queries.md).

## The clause

An XPath statement may end in a `facet accumulate` clause. Each entry is
counted over the statement's whole result set in one pass, whatever `limit` the
statement is executed with, so a `limit` of 0 is the cheapest way to get counts
alone:

```
/jcr:root/content//element(*, nt:file)[jcr:contains(., 'invoice')]
  facet accumulate @jcr:mimeType, top(@mi:tags, 20), @mi:orientation
```

| Entry | Counts |
| --- | --- |
| `@prop` | Every value of the property, with the number of documents carrying it. A multi-valued property contributes each of its values. |
| `top(@prop, N)` | The N most frequent values. |
| `range('label', lo <= @prop < hi)` | The documents whose numeric or date value falls in the range; one entry per label. |

Every String property is a facet dimension (the indexer adds a taxonomy facet
field for each value), so no configuration is needed for a new property. The
built-in `jcr:mimeType`, `jcr:encoding`, `jcr:createdBy` and
`jcr:lastModifiedBy` are dimensions too; `jcr:path`, `jcr:name` and
`jcr:identifier` deliberately are not.

## What the index leaves out

The index keeps one structure per property name, decided by the first item
that has the property: a string, a number or a date, or a boolean. It also
has limits on a string value. Rather than refuse an item for good, the indexer
leaves out what it cannot take and logs a warning that names the item and the
property (`Not all of the properties of <path> (<id>) could be indexed as
they are: …`):

| Case | What is left out |
| --- | --- |
| The property is of another kind than the index has for its name (`status` a string on one item, a number on another) | The property, on the items of the other kind. A string value is still in the full text. |
| A string value of more than 8,191 characters | Its facet. It is still matched exactly, and in the full text. |
| A string value of more than 32,766 bytes in UTF-8 | Its exact match and its facet. It is still in the full text. |
| A property whose name begins with `_` (the index keeps those names for its own fields) | The property. |

The rest of the item is indexed as usual. To make such a property
searchable, give the name one kind across the workspace, or keep long text
out of String properties (in the file's content, which is full text), and
rebuild the index (`documents/search-index-rebuild.md`) when the kind of a
name that is already in it must change.

## Negation

A predicate may be negative alone: `[not(jcr:like(@jcr:mimeType, 'image/%'))]`,
or a group of negations, `[(not(a) and not(b))]`. Lucene itself finds nothing
for a boolean clause made of prohibitions only, so the compiler anchors every
`not(...)` on all documents (`*:* AND NOT(...)`); the predicate then means
what it says, and `x or not(x)` is every document.

## Dimension names

A facet is reported under **the name the statement wrote**, without the
leading `@`:

| Entry | Dimension |
| --- | --- |
| `@jcr:mimeType` | `jcr:mimeType` |
| `top(@mi:tags, 20)` | `mi:tags` |
| `range('small', ...) ... @jcr:contentLength` | `jcr:contentLength` |
| `stats(@jcr:contentLength)` | `stats(jcr:contentLength)` |

The built-in properties are collected from internal index fields
(`jcr:mimeType` from `_mimeType`, `jcr:contentLength` from `_size`), but that
is not visible in the result: the internal name was what a reader used to see,
and it was never what the reader had written.

## Reading the counts

### GraphQL

The `xpath` field, and the `query` field with an XPath statement, return a
`NodeConnection` whose `facets` are the clause's results. They are computed
only when selected, by re-running the statement against the index with no
node fetched, so a page that does not ask for them costs nothing extra:

```graphql
query {
  xpath(query: "//element(*, nt:file) facet accumulate @jcr:mimeType", first: 0) {
    totalCount
    facets {
      dimension
      entries { label count number }
    }
  }
}
```

`count` is the document count; `number` carries the same value as a decimal
(the undivided value of a statistic) and is null only for a statistic that is
undefined because no values were found. The Webtop's
`ContentServiceGraphQL.xpathFacets(statement)` wraps exactly this query.

### Script API (Groovy)

```groovy
def result = XPath.createQuery(statement).limit(0).execute();
def facet = result.getFacetResult().getFacet('jcr:mimeType');
if (facet != null) {
    for (String label : facet.getLabels()) {
        int count = facet.getValue(label);
    }
}
```

`getFacet` accepts the name with or without the leading `@` and returns null
for a dimension the statement did not declare. `getNumber` / `getNumbers`
return the undivided decimal of a statistic.

## Access control

Both readers restrict the index query to the principals of the session that
runs it (`QueryAuthorizables`, the same rule the JCR query layer applies to a
query's nodes: nothing for a system, service or admin session, everyone plus
the anonymous user for a guest, everyone plus the user, its groups and its roles otherwise). The counts
therefore cover exactly the documents the caller could list, and a facet can
never reveal a value from a file the caller cannot read. The script API's
`getFacetResult()` and `getSuggestionResult()` used to skip this restriction;
they no longer do.

## Drill-down

The counts are taken over the statement's own result set. A facet UI that
narrows the statement (`... and @jcr:mimeType='image/png'`) therefore gets the
counts of the narrowed set, which is right for a single-choice drill-down. For
a multiple-choice dimension, where each value's count should ignore that
dimension's own filter, run one count-only statement per dimension with that
dimension's predicate left out.
