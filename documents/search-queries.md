# Search queries: values, types, order and full text

How an XPath statement writes a value, and why a property that was set as a
date, a number or a boolean is written with its type in the statement too —
in a condition and in `order by` — and how `jcr:contains` reads its search
text. The facet clause is in
[search-facets.md](search-facets.md), its statistics in
[search-facet-statistics.md](search-facet-statistics.md).

## Types are written in the statement

The index keeps each property the way it was set: a string as an exact term,
a date as a point in time, a number as a number, a boolean as true or false.
A property that was set as a Date was designed as a date, so the statement
says so as well: the literal it is compared with carries the type, and so
does the property it is sorted by. Nothing is looked up behind the statement;
what the statement writes is how the value is read.

| Literal | Read as |
| --- | --- |
| `'text'` or `"text"` | a string |
| `100`, `-1.5` | a number |
| `true`, `false` | a boolean |
| `xs:dateTime('2026-12-05T00:00:00.000+09:00')`, `xs:date('…')` | a date |
| `xs:decimal('…')`, `xs:double('…')`, `xs:float('…')` | a number |
| `xs:long('…')`, `xs:int('…')`, `xs:integer('…')` | a whole number (refused if it is not one) |
| `xs:boolean('true')`, `xs:boolean('1')` (and `'false'`, `'0'`) | a boolean |
| `xs:string('…')` | a string |

## Conditions

Compare a typed property with a literal of its type:

```
/jcr:root/content//*[@mi:receivedAt >= xs:dateTime('2026-12-05T00:00:00.000+09:00')]
/jcr:root/content//*[@mi:price > xs:decimal('100')]
/jcr:root/content//*[@mi:published = xs:boolean('true')]
```

**A quoted string is a string**, whatever it looks like. Compared with a date,
a number or a boolean property it matches nothing, and the statement does not
fail, so the mistake shows only as an empty result:

| Condition | Result |
| --- | --- |
| `@mi:receivedAt >= '2026-12-05T00:00:00.000+09:00'` | nothing |
| `@mi:receivedAt >= xs:dateTime('2026-12-05T00:00:00.000+09:00')` | the items received since then |
| `@mi:price > '100'` | nothing |
| `@mi:price > 100` or `@mi:price > xs:decimal('100')` | the items over 100 |
| `@mi:published = 'true'` | nothing |
| `@mi:published = true` or `@mi:published = xs:boolean('true')` | the published items |

## Order

`order by @prop` sorts the property as a string. For a date, a number or a
boolean property the statement fails:

```
unexpected docvalues type SORTED_NUMERIC for field 'mi:receivedAt' (expected=SORTED). Re-index with correct docvalues type.
```

The index is right and needs no rebuild; the statement is missing the type.
Write the cast around the property:

```
/jcr:root/var/lib/orders/*[@mi:status = 'open'] order by xs:dateTime(@mi:receivedAt) descending
/jcr:root/content/products/* order by xs:decimal(@mi:price), @mi:name
/jcr:root/content/news/* order by xs:boolean(@mi:pinned) descending, xs:dateTime(@mi:publishedAt) descending
```

Every numeric cast sorts the same way, so `xs:decimal`, `xs:double` and
`xs:long` are interchangeable here. A multi-valued property sorts by its
smallest value. A string property needs no cast.

The built-in properties need no cast either: `@jcr:created`,
`@jcr:lastModified`, `@jcr:contentLength` and `@jcr:depth` sort as what they
are, as do `@jcr:path`, `@jcr:name`, `@jcr:mimeType`, `@jcr:createdBy` and
`@jcr:lastModifiedBy`.

`order by @jcr:score descending` puts the most relevant items first: those in
which the words of `jcr:contains(., '…')` occur more often, in a shorter text,
or are rarer in the workspace. Who may read an item does not count. Add
`@jcr:path` to give items of the same score a fixed order. It is written
`@jcr:score`; `jcr:score()` is not a property and does not sort by relevance.
Without an `order by`, items come in the order of their paths. The GraphQL
field `search`, and the MCP tool on it, order by relevance and then by path.

## Full text

`jcr:contains(., 'text')` matches the items whose full text has the text:
the file content, PDF and Office documents included, and the String
properties. The text is read in the JCR full-text syntax:

| Text | Matches |
| --- | --- |
| `invoice 2026` | items with both words |
| `invoice OR receipt` | items with either word |
| `invoice -draft` | items with `invoice` and without `draft` |
| `"web design"` | the phrase: the words next to each other, in this order |
| `-"web design" web` | items with `web` and without the phrase |
| `-draft` | every item without `draft` |

- Terms separated by spaces are all required.
- `OR`, in capitals, between two terms joins the groups on its sides, so
  `a b OR c` is (`a` and `b`) or `c`. There are no parentheses: for other
  groupings, write several `jcr:contains` joined by `and`, `or` and `not()`
  in the predicate. A lowercase `or`, or an `OR` with no term on one side,
  is an ordinary word.
- A `-` directly in front of a term leaves the term out. A `-` inside a word
  (`e-mail`) is part of the word, and one standing alone is ignored.
- A `"` opens a phrase that runs to the next `"`, or to the end of the text.

Each term is split into words by the workspace's analyzer
(`etc/search/search.yml`), and those words must occur next to each other. A
term the analyzer splits, such as `社内VPN証明書` or `cms:lock`, therefore
matches where the text has it as written, not wherever its parts occur.

The analyzer also leaves out stop words: the parts of speech listed in
`stoptags.txt` (particles, auxiliary verbs, symbols) and the frequent words
in `stopwords.txt` (`これ`, `について`, `ある`, ...). They are neither
indexed nor searched for, so `社内の規則` matches the text 社内の規則 and
`使えない` also matches 使える. A term made only of them, or of punctuation,
drops out: `規則 について` finds what `規則` finds, and so does a statement
that searches for the two words in separate `jcr:contains` joined by `and`.
A statement in which no `jcr:contains(., …)` has a word left finds nothing,
rather than everything under its path.

Inside the text a backslash makes the next character ordinary: `\-1` is the
term `-1`, `\"` a quotation mark inside a phrase, `\\` a backslash. The
string's own quoting comes first (see below), so the term `-1` is written
`'\-1'` or `'\\-1'`.

A script that passes a search box through `jcr:contains` gives its users this
syntax. To search for the words as typed, quote each term and escape `"` and
`\` in it.

`jcr:contains(@prop, 'text')` on a property is different: it matches the
items whose value of `prop` contains the text as one piece, with no syntax:
`*`, `?` and `\` in it are the characters themselves. Upper and lower case
are told apart.
It works on the built-in string properties too (`@jcr:name`, `@jcr:createdBy`,
`@jcr:lastModifiedBy`, `@jcr:mimeType`).

A string property is compared in four ways:

| The value | Condition |
| --- | --- |
| is the text | `@mi:title = 'text'` |
| begins with it | `fn:starts-with(@mi:title, 'text')` |
| ends with it | `jcr:like(@mi:title, '%text')` |
| contains it | `jcr:contains(@mi:title, 'text')` |

In `jcr:like`, `%` stands for any characters and `_` for one; to search for
`%`, `_` or `\` itself, put a backslash before it (`'%50\%'` ends with
`50%`). The other functions have no such characters.

### Analyzer settings in an existing installation

A workspace reads its analyzers from `etc/search/`. The seed ships the
Japanese analyzers with both stop lists filled in, and a file missing from
the folder is written from the same built-in defaults. A file that is there
is never replaced, so an installation set up earlier keeps what it was given:

- `stoptags.txt` and `stopwords.txt` from an earlier seed are empty, and
  nothing is left out.
- A workspace created without a template may have a `search.yml` of `{}`:
  it searches with the standard analyzer, which makes each Japanese
  character a word of its own: `人事` also finds 個人事業, and
  `書き直した` does not find 書き直しました.

To bring such a workspace to the current settings:

1. Copy `search.yml`, `stoptags.txt` and `stopwords.txt` from the seed's
   `config/common/workspaces/system/etc/search/` (in the image,
   `/opt/cms/seed/config/common/workspaces/system/etc/search/`) into
   `<workspace>/etc/search/`, keeping a `search.yml` or a `userdict.txt`
   that holds settings of your own. Do the same in
   `<repository>/etc/workspace-template/etc/search/` for the workspaces
   created later.
2. Run **Search Index Rebuild** in the workspace
   ([search-index-rebuild.md](search-index-rebuild.md)). The rebuilt index
   is made with the settings the folder holds when the rebuild starts, and
   once it is swapped in, searches and new documents use them too; until
   then everything goes on as before. No restart is needed.

## Quoting

The escape character is the backslash. Inside a single-quoted string an
apostrophe is written `\'`; inside a double-quoted one a quotation mark is
written `\"`; in either, a backslash is written `\\`. Doubling the quote is
not an escape: `'it''s'` is two strings side by side, and the statement is
refused as a syntax error.

| Condition | Matches the value `it's` |
| --- | --- |
| `@mi:title = 'it\'s'` | yes |
| `@mi:title = "it's"` | yes |
| `@mi:title = 'it''s'` | no: syntax error |

A backslash in front of any other character is an ordinary character, so
`'C:\temp'` and `'C:\\temp'` both match the value `C:\temp`. A backslash at
the end of a value has to be doubled: `'C:\temp\\'` matches `C:\temp\`, while
in `'C:\temp\'` the last quote is escaped, the string never closes, and the
statement is refused as a syntax error.

| Condition | Matches |
| --- | --- |
| `@mi:path = 'C:\temp'` | `C:\temp` |
| `@mi:path = 'C:\\temp'` | `C:\temp` |
| `@mi:path = 'C:\temp\\'` | `C:\temp\` |
| `@mi:path = 'C:\temp\'` | syntax error |

A script should not escape at all. The query builder takes values as
variables and writes each one as the literal its type needs — a `String`
quoted, with each backslash doubled and each apostrophe written `\'`; a
`Date` as `xs:dateTime('…')`, a `BigDecimal` as
`xs:decimal('…')`, a `Boolean` as `xs:boolean('1')` — so a value set as a
`Date` in Groovy is compared as a date without any further thought
([eip-change-operations.md](eip-change-operations.md), *Finding the work*).
The cast in `order by` is still the author's to write, because there the
statement names a property, not a value.
