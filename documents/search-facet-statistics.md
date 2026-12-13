# Search facet statistics

The `facet accumulate` clause counts values ([search-facets.md](search-facets.md));
it can also aggregate them: sums, averages, minimums and maximums,
percentiles, over the whole result set or per group. Every statistic is
computed in the same single pass over the statement's result set as the
counts, so asking for several costs no second search.

## The functions

| Function | Result | Notes |
| --- | --- | --- |
| `count(@p)` | The number of values | A multi-valued property counts each value; a string property counts the items that have it. |
| `missing(@p)` | The number of items without a value | |
| `sum(@p)` | The total | 0 for an empty result. |
| `min(@p)`, `max(@p)` | The smallest and the largest value | |
| `avg(@p)` | The mean | |
| `variance(@p)` | The sample variance (divided by n − 1) | 0 for a single value. |
| `stddev(@p)` | The sample standard deviation | |
| `percentile(@p, p1, p2, …)` | The percentiles, 0 < p ≤ 100 | Linear interpolation between the closest ranks (the inclusive method). |
| `median(@p)` | The median | The same as `percentile(@p, 50)`. |
| `stats(@p)` | `count`, `missing`, `sum`, `min`, `max`, `avg`, `variance` and `stddev` at once | Cannot be grouped. |

```
/jcr:root/content/orders//element(*, nt:file)[@mi:status = 'paid']
  facet accumulate stats(@mi:total), percentile(@mi:total, 25, 50, 75, 95)
```

With no value to aggregate, `sum` is 0, `count` and `missing` are counts,
and every other statistic is undefined: GraphQL answers `number: null`, and
the script API returns `NaN`.

## Types

As everywhere in a statement ([search-queries.md](search-queries.md)), a
property that was set as a date or a boolean is written with its type:

```
facet accumulate min(xs:dateTime(@mi:receivedAt)), max(xs:dateTime(@mi:receivedAt))
facet accumulate sum(xs:boolean(@mi:paid)), avg(xs:boolean(@mi:paid))
```

Without the cast the values are read as numbers and the result is
meaningless (a tiny fraction for every date), with no error. A date's
statistics come back as epoch milliseconds, a boolean's as 0 and 1, so the
average of a boolean is the share of items where it is true. A number
property needs no cast.

## Groups

A last argument groups the statistic. A **string** property gives one
result per value, largest first:

```
facet accumulate top(@mi:category, 10), sum(@mi:total, @mi:category), avg(@mi:total, @mi:category)
```

A **number or date** grouping property is grouped by the `range()` entries
the same clause declares for it, in the order they are declared:

```
facet accumulate
  range('small', xs:decimal('0') <= @mi:total < xs:decimal('1000')),
  range('large', xs:decimal('1000') <= @mi:total <= xs:decimal('100000')),
  sum(@mi:quantity, @mi:total)
```

A date grouping property is cast in the grouping argument. Without the cast
nothing falls in any range and every group's result is 0, again with no
error:

```
facet accumulate
  range('2026-12-02', xs:dateTime('2026-12-02T00:00:00.000+09:00') <= @mi:receivedAt < xs:dateTime('2026-12-03T00:00:00.000+09:00')),
  range('2026-12-03', xs:dateTime('2026-12-03T00:00:00.000+09:00') <= @mi:receivedAt < xs:dateTime('2026-12-04T00:00:00.000+09:00')),
  sum(@mi:quantity, xs:dateTime(@mi:receivedAt))
```

A grouped `percentile` takes one percentile, because each group carries one
number; write one expression per percentile. `stats` cannot be grouped.
Both are refused as invalid syntax.

## The largest groups

`top()` takes an aggregate as well as a property: the groups ordered by the
aggregate, largest first, cut at N.

```
facet accumulate top(sum(@mi:total, @mi:category), 10)
```

It works for `range()` groups too. All groups were computed in the one pass,
so the cut costs nothing extra.

## Names and labels

A statistic is reported under the expression as written, normalised: the
property names without `@`, the arguments separated by commas, and any `xs:`
cast left out. It never collides with the count facet of the same property.

| Expression | Dimension | Labels |
| --- | --- | --- |
| `sum(@mi:total)` | `sum(mi:total)` | `value` |
| `stats(@mi:total)` | `stats(mi:total)` | `count`, `missing`, `sum`, `min`, `max`, `avg`, `variance`, `stddev` |
| `percentile(@mi:total, 50, 95)` | `percentile(mi:total,50,95)` | `50`, `95` |
| `median(@mi:total)` | `median(mi:total)` | `value` |
| `sum(@mi:total, @mi:category)` | `sum(mi:total,mi:category)` | the category values, largest first |
| `sum(@mi:quantity, xs:dateTime(@mi:receivedAt))` | `sum(mi:quantity,mi:receivedAt)` | the `range()` labels |
| `top(sum(@mi:total, @mi:category), 10)` | `sum(mi:total,mi:category)` | the ten largest category values |

## Reading the results

Statistics are decimals. In GraphQL read `number`; `count` is the same value
cut to a whole number, and a value beyond the range of an int — a date in
epoch milliseconds — does not fit in it:

```graphql
query {
  xpath(query: "/jcr:root/content/orders//element(*, nt:file) facet accumulate stats(@mi:total)", first: 0) {
    facets { dimension entries { label number } }
  }
}
```

In a script use `getNumber(label)` or `getNumbers()`; `getValue` and
`getValues` return ints and cut a statistic down:

```groovy
def result = XPath.createQuery(statement).limit(0).execute();
def facet = result.getFacetResult().getFacet('sum(mi:total,mi:category)');
for (String label : facet.getLabels()) {
    BigDecimal total = facet.getNumber(label) as BigDecimal;
}
```

## Limits

- Statistics read the values the index already keeps for sorting, so they
  need no change to the index. A multi-valued number, date or boolean
  property contributes every value; an item indexed before multi-valued
  properties were kept whole carries only its first value until the index is
  rebuilt ([search-index-rebuild.md](search-index-rebuild.md)).
- Grouping by a multi-valued string property adds the item to every group of
  its values, as the counts do.
- `percentile` and `median` keep the values in memory and are exact: 8 bytes
  a value, per group when grouped. Past
  `org.mintjams.searchindex.percentileExactLimit` values (a framework
  property, default 1,000,000, at least 100) they switch to an approximation
  with bounded memory, whose error is smallest at the tails. `min` and `max`
  are always exact.
