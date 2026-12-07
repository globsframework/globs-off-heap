package org.globsframework.shared.mem.doc;

import org.globsframework.core.functional.FunctionalKeyBuilder;
import org.globsframework.core.functional.FunctionalKeyBuilderFactory;
import org.globsframework.core.metamodel.GlobType;
import org.globsframework.core.metamodel.GlobTypeBuilder;
import org.globsframework.core.metamodel.GlobTypeBuilderFactory;
import org.globsframework.core.metamodel.annotations.MaxSize;
import org.globsframework.core.metamodel.fields.GlobArrayField;
import org.globsframework.core.metamodel.fields.GlobField;
import org.globsframework.core.metamodel.fields.IntegerField;
import org.globsframework.core.metamodel.fields.StringField;
import org.globsframework.core.model.Glob;
import org.globsframework.shared.mem.hash.OffHeapHashAccess;
import org.globsframework.shared.mem.hash.OffHeapHashService;
import org.globsframework.shared.mem.hash.OffHeapReadHashService;
import org.globsframework.shared.mem.hash.OffHeapUpdaterService;
import org.globsframework.shared.mem.model.Heap7BitsString;
import org.globsframework.shared.mem.model.HeapInline;
import org.globsframework.shared.mem.model.HeapMaxElement;
import org.globsframework.shared.mem.tree.OffHeapNotUniqueIndex;
import org.globsframework.shared.mem.tree.OffHeapReadTreeService;
import org.globsframework.shared.mem.tree.OffHeapRef;
import org.globsframework.shared.mem.tree.OffHeapRefs;
import org.globsframework.shared.mem.tree.OffHeapTreeService;
import org.globsframework.shared.mem.tree.OffHeapUniqueIndex;
import org.globsframework.shared.mem.tree.OffHeapWriteTreeService;
import org.globsframework.shared.mem.tree.ReadOffHeapMultiIndex;
import org.globsframework.shared.mem.tree.ReadOffHeapUniqueIndex;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Executes the snippets and claims of {@code doc/cookbook.md}. When one of them changes, change the
 * other.
 */
public class CookbookTest {

    public static class Person {
        public static final GlobType TYPE;
        public static final IntegerField ID;
        public static final StringField NAME;
        public static final IntegerField AGE;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Person");
            ID = builder.declareIntegerField("id");
            NAME = builder.declareStringField("name");
            AGE = builder.declareIntegerField("age");
            TYPE = builder.build();
        }
    }

    public static class Address {
        public static final GlobType TYPE;
        public static final StringField CITY;

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Address");
            CITY = builder.declareStringField("city");
            TYPE = builder.build();
        }
    }

    public static class Employee {
        public static final GlobType TYPE;
        public static final IntegerField ID;
        public static final StringField NAME;
        public static final GlobField<Address> ADDRESS;        // HeapInline
        public static final GlobArrayField<Address> PREVIOUS;  // HeapMaxElement.create(2), own file + offsets
        public static final StringField LABEL;                 // MaxSize + Heap7BitsString, inline

        static {
            GlobTypeBuilder builder = GlobTypeBuilderFactory.create("Employee");
            ID = builder.declareIntegerField("id");
            NAME = builder.declareStringField("name");
            ADDRESS = builder.declareGlobField("address", () -> Address.TYPE, HeapInline.UNIQUE_GLOB);
            PREVIOUS = builder.declareGlobArrayField("previous", () -> Address.TYPE, HeapMaxElement.create(2));
            LABEL = builder.declareStringField("label", MaxSize.create(15), Heap7BitsString.UNIQUE_GLOB);
            TYPE = builder.build();
        }
    }

    private static List<Glob> people(int count) {
        List<Glob> people = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            people.add(Person.TYPE.instantiate()
                    .set(Person.ID, i)
                    .set(Person.NAME, "Person " + (i % 10))
                    .set(Person.AGE, 20 + (i % 50)));
        }
        return people;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    @Test
    public void treeWriteOnceThenReadThroughIndexes() throws IOException {
        List<Glob> people = people(100);

        OffHeapTreeService service = OffHeapTreeService.create(Person.TYPE);

        FunctionalKeyBuilder idKey = FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.ID).create();
        OffHeapUniqueIndex idIndex = service.declareUniqueIndex("idIndex", idKey);

        FunctionalKeyBuilder nameKey = FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.NAME).create();
        OffHeapNotUniqueIndex nameIndex = service.declareNotUniqueIndex("nameIndex", nameKey);

        Path dir = Files.createTempDirectory("offheap-cookbook-tree");
        try {
            try (OffHeapWriteTreeService writer = service.createWrite(dir)) {
                writer.save(people);
            }
            // files written: one record file per type, one string file, one file per index
            assertTrue(Files.exists(dir.resolve("content.data_Person")));
            assertTrue(Files.exists(dir.resolve("strings.data")));
            assertTrue(Files.exists(dir.resolve("idIndexUnique.data")));
            assertTrue(Files.exists(dir.resolve("nameIndexMany.data")));

            Arena arena = Arena.ofShared();   // the caller owns the arena, keep it open while reading
            try (OffHeapReadTreeService reader = service.createRead(dir, arena)) {
                // unique index: one ref
                ReadOffHeapUniqueIndex readIdIndex = reader.getIndex(idIndex);
                OffHeapRef ref = readIdIndex.find(idKey.create().set(Person.ID, 42).create());
                assertNotEquals(OffHeapRef.NULL, ref);
                Glob person = reader.read(ref);
                assertEquals("Person 2", person.get(Person.NAME));   // 42 % 10
                assertEquals(62, person.get(Person.AGE).intValue()); // 20 + 42 % 50

                // absent key: OffHeapRef.NULL, and read(OffHeapRef.NULL) returns null
                OffHeapRef absent = readIdIndex.find(idKey.create().set(Person.ID, 1000).create());
                assertEquals(OffHeapRef.NULL, absent);
                assertNull(reader.read(OffHeapRef.NULL));

                // non-unique index: a set of refs — the 10 ids ending in 5
                ReadOffHeapMultiIndex readNameIndex = reader.getIndex(nameIndex);
                OffHeapRefs refs = readNameIndex.find(nameKey.create().set(Person.NAME, "Person 5").create());
                assertEquals(10, refs.size());
                List<Glob> found = new ArrayList<>();
                int count = reader.read(refs, found::add);
                assertEquals(10, count);
                for (Glob glob : found) {
                    assertEquals("Person 5", glob.get(Person.NAME));
                    assertEquals(5, glob.get(Person.ID).intValue() % 10);
                }

                // full scan — the consumer's boolean is ignored, the walk goes to the end
                AtomicInteger visited = new AtomicInteger();
                reader.readAll(glob -> {
                    visited.incrementAndGet();
                    return false;
                });
                assertEquals(100, visited.get());
            } finally {
                arena.close();
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void treeSearchMatchesOnKeyPrefix() throws IOException {
        OffHeapTreeService service = OffHeapTreeService.create(Person.TYPE);

        FunctionalKeyBuilder nameAgeKey = FunctionalKeyBuilderFactory.create(Person.TYPE)
                .add(Person.NAME).add(Person.AGE).create();
        OffHeapNotUniqueIndex nameAgeIndex = service.declareNotUniqueIndex("nameAgeIndex", nameAgeKey);

        Path dir = Files.createTempDirectory("offheap-cookbook-search");
        try {
            try (OffHeapWriteTreeService writer = service.createWrite(dir)) {
                writer.save(people(100));
            }
            try (Arena arena = Arena.ofShared();
                 OffHeapReadTreeService reader = service.createRead(dir, arena)) {
                ReadOffHeapMultiIndex index = reader.getIndex(nameAgeIndex);

                // prefix: name only → all 10 records under that name
                OffHeapRefs allAges = index.search(nameAgeKey.create().set(Person.NAME, "Person 5").create());
                assertEquals(10, allAges.size());

                // fields set past the prefix act as a filter: name "Person 5" + age 25 → ids 5 and 55
                OffHeapRefs exact = index.search(nameAgeKey.create()
                        .set(Person.NAME, "Person 5").set(Person.AGE, 25).create());
                List<Glob> globs = new ArrayList<>();
                reader.read(exact, globs::add);
                assertEquals(2, globs.size());
                for (Glob glob : globs) {
                    assertEquals("Person 5", glob.get(Person.NAME));
                    assertEquals(25, glob.get(Person.AGE).intValue());
                }
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void treeReadAllWithOnlyFields() throws IOException {
        OffHeapTreeService service = OffHeapTreeService.create(Person.TYPE);
        service.declareUniqueIndex("idIndex",
                FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.ID).create());

        Path dir = Files.createTempDirectory("offheap-cookbook-subset");
        try {
            try (OffHeapWriteTreeService writer = service.createWrite(dir)) {
                writer.save(people(100));
            }
            try (Arena arena = Arena.ofShared();
                 OffHeapReadTreeService reader = service.createRead(dir, arena)) {
                List<Glob> subset = new ArrayList<>();
                reader.readAll(subset::add, field -> field == Person.ID || field == Person.NAME);
                assertEquals(100, subset.size());
                for (Glob glob : subset) {
                    assertTrue(glob.isSet(Person.ID));
                    assertTrue(glob.isSet(Person.NAME));
                    assertFalse(glob.isSet(Person.AGE));   // not selected: not decoded
                }
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void hashReadByKeyAndUpdateInPlace() throws IOException {
        List<Glob> people = people(100);

        OffHeapHashService hashService = OffHeapHashService.create(Person.TYPE);
        FunctionalKeyBuilder idKey = FunctionalKeyBuilderFactory.create(Person.TYPE).add(Person.ID).create();
        hashService.declare("id", idKey, 20_000);   // rounded up to a power of two

        Path dir = Files.createTempDirectory("offheap-cookbook-hash");
        try {
            hashService.createWriter(dir).save(people);

            try (Arena arena = Arena.ofShared()) {
                OffHeapReadHashService readService = hashService.createReader(dir, arena, GlobType::instantiate);
                OffHeapHashAccess reader = readService.getReader("id");

                Glob found = reader.get(idKey.create().set(Person.ID, 42).create());
                assertEquals("Person 2", found.get(Person.NAME));
                assertEquals(62, found.get(Person.AGE).intValue());

                // key built from an existing Glob
                assertEquals("Person 3", reader.get(idKey.proxy(people.get(43))).get(Person.NAME));

                // absent key → null
                assertNull(reader.get(idKey.create().set(Person.ID, 1000).create()));

                AtomicInteger visited = new AtomicInteger();
                reader.readAll(glob -> {
                    visited.incrementAndGet();
                    return true;
                });
                assertEquals(100, visited.get());

                // in-place update: replaces the entry matching the key
                try (Arena updaterArena = Arena.ofShared()) {
                    OffHeapUpdaterService updater = hashService.createUpdater(dir, updaterArena);
                    int notMeaningful = updater.update(Person.TYPE.instantiate()
                            .set(Person.ID, 42).set(Person.NAME, "New name").set(Person.AGE, 30));
                    assertEquals(0, notMeaningful);   // not meaningful yet, always 0
                }

                // a reader created before the update sees the new values through its own mapping
                Glob updated = reader.get(idKey.create().set(Person.ID, 42).create());
                assertEquals("New name", updated.get(Person.NAME));
                assertEquals(30, updated.get(Person.AGE).intValue());
                // the other entries are untouched
                assertEquals("Person 3", reader.get(idKey.create().set(Person.ID, 43).create()).get(Person.NAME));
            }
        } finally {
            deleteRecursively(dir);
        }
    }

    @Test
    public void layoutAnnotationsRoundTrip() throws IOException {
        OffHeapTreeService service = OffHeapTreeService.create(Employee.TYPE);
        FunctionalKeyBuilder idKey = FunctionalKeyBuilderFactory.create(Employee.TYPE).add(Employee.ID).create();
        OffHeapUniqueIndex idIndex = service.declareUniqueIndex("idIndex", idKey);

        Glob e1 = Employee.TYPE.instantiate()
                .set(Employee.ID, 1)
                .set(Employee.NAME, "Marc")
                .set(Employee.ADDRESS, Address.TYPE.instantiate().set(Address.CITY, "Paris"))       // inline
                .set(Employee.PREVIOUS, new Glob[]{                                                  // own file + offsets
                        Address.TYPE.instantiate().set(Address.CITY, "Lyon"),
                        Address.TYPE.instantiate().set(Address.CITY, "Rome")})
                .set(Employee.LABEL, "boss");                                                        // inline 7-bit
        Glob e2 = Employee.TYPE.instantiate()
                .set(Employee.ID, 2)
                .set(Employee.NAME, "Anna")
                .set(Employee.ADDRESS, Address.TYPE.instantiate().set(Address.CITY, "Lille"))
                .set(Employee.PREVIOUS, new Glob[]{Address.TYPE.instantiate().set(Address.CITY, "Marseille")});
        // e2.LABEL left unset

        Path dir = Files.createTempDirectory("offheap-cookbook-annotations");
        try {
            try (OffHeapWriteTreeService writer = service.createWrite(dir)) {
                writer.save(List.of(e1, e2));
            }
            try (Arena arena = Arena.ofShared();
                 OffHeapReadTreeService reader = service.createRead(dir, arena)) {
                ReadOffHeapUniqueIndex readIdIndex = reader.getIndex(idIndex);

                Glob r1 = reader.read(readIdIndex.find(idKey.create().set(Employee.ID, 1).create()));
                assertEquals("Marc", r1.get(Employee.NAME));
                assertEquals("Paris", r1.get(Employee.ADDRESS).get(Address.CITY));        // HeapInline
                Glob[] previous = r1.get(Employee.PREVIOUS);
                assertEquals(2, previous.length);
                assertEquals("Lyon", previous[0].get(Address.CITY));
                assertEquals("Rome", previous[1].get(Address.CITY));
                assertEquals("boss", r1.get(Employee.LABEL));                             // MaxSize + Heap7BitsString

                Glob r2 = reader.read(readIdIndex.find(idKey.create().set(Employee.ID, 2).create()));
                assertEquals("Lille", r2.get(Employee.ADDRESS).get(Address.CITY));
                assertEquals("Marseille", r2.get(Employee.PREVIOUS)[0].get(Address.CITY));
                assertNull(r2.get(Employee.LABEL));   // pitfall: an unset @MaxSize string reads back as null
            }

            // pitfall: @MaxSize without allow_truncate throws on save when the value is too long
            Path tooLongDir = Files.createTempDirectory("offheap-cookbook-toolong");
            try {
                Glob bad = Employee.TYPE.instantiate()
                        .set(Employee.ID, 3)
                        .set(Employee.LABEL, "this label is way too long");   // > 15 chars
                assertThrows(IllegalArgumentException.class, () -> {
                    try (OffHeapWriteTreeService writer = service.createWrite(tooLongDir)) {
                        writer.save(List.of(bad));
                    }
                });
            } finally {
                deleteRecursively(tooLongDir);
            }
        } finally {
            deleteRecursively(dir);
        }
    }
}
