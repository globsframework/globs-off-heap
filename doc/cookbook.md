# globs-shared cookbook

`org.globsframework:globs-off-heap` — store Globs in memory-mapped files outside the Java heap: a write-once
**tree** store read through sorted indexes, and a **hash** store with in-place update. Java 22+ (Foreign Memory
API, no preview flags). Read the core cookbook first (declaring a `GlobType`, `Glob` vs `MutableGlob`,
set/unset). Every snippet is executed by
`src/test/java/org/globsframework/shared/mem/doc/CookbookTest.java`: keep the two in sync.

```java
import org.globsframework.core.functional.FunctionalKeyBuilder;
import org.globsframework.core.functional.FunctionalKeyBuilderFactory;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.metamodel.annotations.ArraySize;      // core
import org.globsframework.core.metamodel.annotations.MaxSize;        // core
import org.globsframework.core.metamodel.fields.*;
import org.globsframework.core.model.Glob;
import org.globsframework.shared.mem.hash.*;       // OffHeapHashService, OffHeapReadHashService, OffHeapHashAccess, …
import org.globsframework.shared.mem.model.*;      // HeapInline, HeapMaxElement, Heap7BitsString, HeapLoopRead
import org.globsframework.shared.mem.tree.*;       // OffHeapTreeService, OffHeapRef, OffHeapRefs, …

import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
```

## Declaring a type

Same as core — the off-heap record layout is derived from the `GlobType` alone, so **every declared field is
stored** (there is no "transient"):

```java
public class Person {
    public static final GlobType TYPE;
    public static final IntegerField ID;
    public static final StringField NAME;
    public static final IntegerField AGE;

    static {
        GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Person");
        ID   = builder.declareIntegerField("id");
        NAME = builder.declareStringField("name");
        AGE  = builder.declareIntegerField("age");
        TYPE = builder.build();
    }
}
```

Supported field kinds: boolean / int / long / double, `LocalDate`, `ZonedDateTime`, variable-size `String`
(interned once into a shared `strings.data` file), `@MaxSize` string (stored inline), `@ArraySize` int array
(inline), `GlobField` / `GlobArrayField` (the target type gets its own file, referenced by an 8-byte offset —
or embedded, see the annotations). Union fields (`GlobUnionField`, `GlobArrayUnionField`) are **not**
supported and are rejected at layout time.

## Tree store: write once, read through indexes

Indexes are declared on the service **before** the write; `save` sorts the data into them. There is no
update and no delete: to change the data, save the whole collection again. One store per directory.

```java
List<Glob> people = new ArrayList<>();                 // Person.TYPE.instantiate().set(ID, i)…
for (int i = 0; i < 100; i++) {
    people.add(Person.TYPE.instantiate()
            .set(Person.ID, i)
            .set(Person.NAME, "Person " + (i % 10))
            .set(Person.AGE, 20 + (i % 50)));
}

OffHeapTreeService service = OffHeapTreeService.create(Person.TYPE);

FunctionalKeyBuilder idKey = FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.ID).create();
OffHeapUniqueIndex idIndex = service.declareUniqueIndex("idIndex", idKey);

FunctionalKeyBuilder nameKey = FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.NAME).create();
OffHeapNotUniqueIndex nameIndex = service.declareNotUniqueIndex("nameIndex", nameKey);

Path dir = Files.createTempDirectory("offheap-tree");
try (OffHeapWriteTreeService writer = service.createWrite(dir)) {
    writer.save(people);
}
// files written: content.data_Person, strings.data, idIndexUnique.data, nameIndexMany.data

Arena arena = Arena.ofShared();                        // the caller owns the arena, keep it open while reading
try (OffHeapReadTreeService reader = service.createRead(dir, arena)) {
    // unique index: one ref — OffHeapRef.NULL when absent, and read(OffHeapRef.NULL) returns null
    ReadOffHeapUniqueIndex readIdIndex = reader.getIndex(idIndex);
    OffHeapRef ref = readIdIndex.find(idKey.create().set(Person.ID, 42).create());
    Glob person = reader.read(ref);                    // person.get(NAME) == "Person 2", person.get(AGE) == 62

    // non-unique index: a set of refs
    ReadOffHeapMultiIndex readNameIndex = reader.getIndex(nameIndex);
    OffHeapRefs refs = readNameIndex.find(nameKey.create().set(Person.NAME, "Person 5").create());
    int count = reader.read(refs, glob -> {            // int read(OffHeapRefs, DataConsumer)
        System.out.println(glob.get(Person.ID));
        return true;                                   // the boolean is only honoured by warmup(), not by read/readAll
    });

    // full scan
    reader.readAll(glob -> {
        System.out.println(glob.get(Person.ID));
        return true;
    });
}
```

- `find(key)` requires every field of the index key to be set and returns the exact matches. `search(key)`
  matches on a **prefix** of a multi-field key — set only the leading fields and get the whole range; fields
  set past the prefix act as an extra filter:

```java
FunctionalKeyBuilder nameAgeKey = FunctionalKeyBuilderFactory.create(Person.TYPE)
        .add(Person.NAME).add(Person.AGE).create();
OffHeapNotUniqueIndex nameAgeIndex = service.declareNotUniqueIndex("nameAgeIndex", nameAgeKey);
// … declare before createWrite, save, createRead …
OffHeapRefs allAges = reader.getIndex(nameAgeIndex)
        .search(nameAgeKey.create().set(Person.NAME, "Person 5").create());          // all 10 under that name
OffHeapRefs exact = reader.getIndex(nameAgeIndex)
        .search(nameAgeKey.create().set(Person.NAME, "Person 5").set(Person.AGE, 25).create());
```

- Reading a subset of fields on a wide type — only the fields passing the predicate are decoded:

```java
reader.readAll(glob -> { … }, field -> field == Person.ID || field == Person.NAME);
```

## Hash store: read by key, update in place

```java
OffHeapHashService hashService = OffHeapHashService.create(Person.TYPE);
hashService.declare("id", idKey, 20_000);   // size = wanted table size, rounded up to a power of two

Path dir = Files.createTempDirectory("offheap-hash");
hashService.createWriter(dir).save(people);

OffHeapReadHashService readService =
        hashService.createReader(dir, Arena.ofShared(), GlobType::instantiate);
OffHeapHashAccess reader = readService.getReader("id");
Glob found = reader.get(idKey.create().set(Person.ID, 42).create());   // null when absent
Glob byGlob = reader.get(idKey.proxy(person));                         // key built from an existing Glob
reader.readAll(glob -> true);

// in-place update: writes the new record into a spare slot, repoints the index, frees the old slot
OffHeapUpdaterService updater = hashService.createUpdater(dir, Arena.ofShared());
int notMeaningful = updater.update(Person.TYPE.instantiate()
        .set(Person.ID, 42).set(Person.NAME, "New name").set(Person.AGE, 30));   // always 0 for now
Glob updated = reader.get(idKey.create().set(Person.ID, 42).create());  // updated.get(NAME) == "New name"
```

- `update` is keyed like the index: it replaces the entry whose key matches. The old slot is stamped with the
  current time and only recycled about a second later, so a reader mid-read on the old record is not
  overwritten under it. The returned `int` is not meaningful yet (always 0). `update` is `synchronized`.
- The writer reserves a fixed headroom — 100 spare records per data file, 100 spare index buckets, roughly
  double the string file. Beyond that `update` fails with *No free space* / *No more space for strings.
  Growth not yet supported*: size the initial `save` accordingly.
- The updater maps the files read-write, a reader read-only; a reader created before an update sees the new
  values through its own mapping.

## Layout annotations

These live in `org.globsframework.shared.mem.model` and follow the framework's Glob-annotation convention —
pass `X.UNIQUE_GLOB` (or `X.create(...)`) when declaring the field. Core's `@MaxSize` and `@ArraySize` are read
too.

| Annotation | On | Effect |
| --- | --- | --- |
| `HeapMaxElement.create(n)` | `GlobArrayField` — **required** | fixes the number of slots reserved in the record; no layout without it |
| `HeapInline.UNIQUE_GLOB` | `GlobField`, `GlobArrayField` | embeds the target record inside the parent instead of writing it to its own file and referencing it by offset |
| `Heap7BitsString.UNIQUE_GLOB` | `StringField` with `@MaxSize` | one byte per character instead of two — 7-bit characters only |
| `HeapLoopRead.UNIQUE_GLOB` | `GlobType` | forces the looped record reader instead of the generated walk — only with a benchmark behind it, it changes nothing when nothing generates |
| `MaxSize.create(n)` / `MaxSize.create(n, allowTruncate)` (core) | `StringField` | inline fixed-size storage; without `allow_truncate`, an over-long value throws `IllegalArgumentException` on save |
| `ArraySize.create(n)` (core) | `IntegerArrayField` | inline length + fixed-size `int[n]` |

```java
subObject = builder.declareGlobField("subObject", () -> SubType.TYPE, HeapInline.UNIQUE_GLOB);
children  = builder.declareGlobArrayField("children", () -> SubType.TYPE,
                                          HeapInline.UNIQUE_GLOB, HeapMaxElement.create(3));
label     = builder.declareStringField("label", MaxSize.create(15), Heap7BitsString.UNIQUE_GLOB);
```

## Pitfalls

- **Declare the indexes before `createWrite`, and read with the same declarations.** The read service must be
  built from the same `GlobType` and the same index declarations as the write. There is no schema header:
  changing the type changes the record layout, and old files are not readable by the new layout.
- **One store per directory.** Never point two stores (or a write and a stale read) at the same directory; in
  tests, use a fresh `Files.createTempDirectory` per store — leftover files from a previous run make reads
  fail confusingly.
- **The caller owns the `Arena`.** `createRead` / `createReader` / `createUpdater` map the files into the arena
  you pass and never close it; closing the arena invalidates every subsequent read (and the service must not
  outlive it). Use `Arena.ofShared()` when several threads read the same store. Reads are thread-safe once the
  service is built; writes are not — one writer, no concurrent readers on the files being written.
- **`find` needs the whole key, `search` takes a prefix.** An absent key is `OffHeapRef.NULL` (unique) or
  `OffHeapRefs.NULL` — an empty set (non-unique) — and `read(OffHeapRef.NULL)` returns `null`.
- **`readAll` / `read` ignore the consumer's boolean** — the walk always goes to the end; only `warmup(...)`
  stops on `false`.
- **`isSet` vs `isNull` round-trips for every field kind except `@MaxSize` strings**, where an unset value
  reads back as an explicit `null`.
- **Hash update at volume is currently unreliable in this workspace**: `OffHeapHashServiceImplTest.update`
  (thousands of `update` calls in a loop) is `@Disabled("test fail")`. The supported, tested path is
  `updater.update(glob)` replacing the entry that matches the key — see
  `OffHeapHashMultiFieldKeyTest.updateReplacesTheMatchingEntryOnly`. Keep the number of updates within the
  headroom reserved at write time.
