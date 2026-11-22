package org.globsframework.shared.mem.field.handleacces;

import org.globsframework.core.metamodel.fields.DoubleField;
import org.globsframework.core.metamodel.fields.Field;
import org.globsframework.core.model.Glob;
import org.globsframework.core.model.MutableGlob;
import org.globsframework.core.model.globaccessor.set.GlobSetAccessor;
import org.globsframework.core.model.globaccessor.set.GlobSetDoubleAccessor;
import org.globsframework.shared.mem.tree.impl.read.ReadContext;
import org.globsframework.shared.mem.tree.impl.write.SaveContext;

import java.lang.foreign.GroupLayout;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public record DoubleFieldHandleAccess(long fieldOffset, DoubleField field, GlobSetDoubleAccessor setAccessor) implements HandleAccess {

    public DoubleFieldHandleAccess(long fieldOffset, DoubleField field) {
        this(fieldOffset, field, field.getGlobType().getSetAccessor(field));
    }

    public static HandleAccess create(GroupLayout groupLayout, DoubleField field) {
        return new DoubleFieldHandleAccess(groupLayout.byteOffset(MemoryLayout.PathElement.groupElement(field.getName())), field);
    }

    @Override
    public Field getField() {
        return field;
    }

    @Override
    public void save(Glob data, MemorySegment memorySegment, long offset, SaveContext saveContext) {
        final double value = data.get(field, 0);
        memorySegment.set(ValueLayout.JAVA_DOUBLE, offset + fieldOffset, value);
    }

    @Override
    public void readAtOffset(MutableGlob data, MemorySegment memorySegment, long offset, ReadContext readContext) {
        setAccessor.set(data, memorySegment.get(ValueLayout.JAVA_DOUBLE, offset + fieldOffset));
    }
}
