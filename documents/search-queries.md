# Search queries: values, types and order

How an XPath statement writes a value, and why a property that was set as a
date, a number or a boolean is written with its type in the statement too —
in a condition and in `order by`. The facet clause is in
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
