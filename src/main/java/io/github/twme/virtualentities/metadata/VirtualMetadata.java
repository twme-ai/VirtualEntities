package io.github.twme.virtualentities.metadata;

import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataType;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Mutable, type-safe metadata values backed by a versioned schema. */
public final class VirtualMetadata {
    private final EntityMetadataSchema schema;
    private final Map<String, Value> values = new LinkedHashMap<>();
    private final Set<String> changedFields = new LinkedHashSet<>();

    public VirtualMetadata(EntityMetadataSchema schema) {
        this.schema = Objects.requireNonNull(schema, "schema");
    }

    public EntityMetadataSchema schema() {
        return schema;
    }

    public synchronized <T> VirtualMetadata set(MetadataKey<T> key, T value) {
        Objects.requireNonNull(key, "key");
        MetadataField field = schema.require(key.fieldName());
        T checkedValue = copy(Objects.requireNonNull(value, "value"));
        values.put(
                key.fieldName(),
                new Value(
                        field.index(),
                        key.type(field.dataType()),
                        key.encode(field.dataType(), checkedValue),
                        key.type(),
                        checkedValue
                )
        );
        changedFields.add(key.fieldName());
        return this;
    }

    /** Returns an explicitly assigned value without consulting the schema's textual default. */
    @SuppressWarnings("unchecked")
    public synchronized <T> Optional<T> get(MetadataKey<T> key) {
        Objects.requireNonNull(key, "key");
        Value value = values.get(key.fieldName());
        if (value == null) {
            return Optional.empty();
        }
        MetadataField field = schema.require(key.fieldName());
        key.type(field.dataType());
        if (!key.type().equals(value.logicalType())) {
            throw new IllegalArgumentException(
                    "Metadata key type does not match the explicitly assigned value for '" + key.fieldName() + "'"
            );
        }
        return Optional.of(copy((T) value.logicalValue()));
    }

    /** Returns whether a value has been explicitly assigned for the key's field name. */
    public synchronized boolean contains(MetadataKey<?> key) {
        return values.containsKey(Objects.requireNonNull(key, "key").fieldName());
    }

    /**
     * Atomically enables or disables every bit in {@code mask} while preserving all other bits.
     * An unassigned field starts at zero; disabling it therefore stores an explicit zero value.
     *
     * @param key a byte-backed metadata key
     * @param mask the non-zero bits to update
     * @param enabled whether the masked bits should be enabled
     * @return this metadata container
     */
    public synchronized VirtualMetadata setFlag(MetadataKey<Byte> key, byte mask, boolean enabled) {
        ResolvedByteKey resolved = resolveByteKey(key, mask);
        int current = Byte.toUnsignedInt(explicitByteValue(resolved));
        int maskBits = Byte.toUnsignedInt(mask);
        byte updated = (byte) (enabled ? current | maskBits : current & ~maskBits);
        values.put(
                key.fieldName(),
                new Value(resolved.field().index(), resolved.type(), updated, key.type(), updated)
        );
        changedFields.add(key.fieldName());
        return this;
    }

    /**
     * Atomically enables or disables a reviewed semantic flag.
     *
     * @param flag the key-bound semantic flag
     * @param enabled whether the flag should be enabled
     * @return this metadata container
     */
    public synchronized VirtualMetadata setFlag(MetadataFlag flag, boolean enabled) {
        Objects.requireNonNull(flag, "flag");
        return setFlag(flag.key(), flag.mask(), enabled);
    }

    /**
     * Returns whether every bit in {@code mask} is enabled, treating an unassigned field as zero.
     *
     * @param key a byte-backed metadata key
     * @param mask the non-zero bits to inspect
     * @return whether all masked bits are enabled
     */
    public synchronized boolean isFlagSet(MetadataKey<Byte> key, byte mask) {
        ResolvedByteKey resolved = resolveByteKey(key, mask);
        int maskBits = Byte.toUnsignedInt(mask);
        return (Byte.toUnsignedInt(explicitByteValue(resolved)) & maskBits) == maskBits;
    }

    /**
     * Returns whether every bit in a reviewed semantic flag is enabled.
     *
     * @param flag the key-bound semantic flag
     * @return whether the flag is enabled
     */
    public synchronized boolean isFlagSet(MetadataFlag flag) {
        Objects.requireNonNull(flag, "flag");
        return isFlagSet(flag.key(), flag.mask());
    }

    public synchronized VirtualMetadata remove(MetadataKey<?> key) {
        String fieldName = Objects.requireNonNull(key, "key").fieldName();
        values.remove(fieldName);
        changedFields.remove(fieldName);
        return this;
    }

    public synchronized List<EntityData<?>> entityData() {
        return entityData(values.values());
    }

    /**
     * Returns every field assigned since the previous call and marks those assignments as synchronized.
     * Assigning an equal value still counts as a change, because clients restart some effects, such as
     * display interpolation, whenever a field is received again.
     * {@code VirtualEntity} calls this while sending metadata; calling it elsewhere hides the returned
     * fields from {@code VirtualEntity#syncMetadataChanges()}.
     *
     * @return the assigned fields ordered by index
     */
    public synchronized List<EntityData<?>> takeChangedEntityData() {
        List<Value> changed = changedFields.stream().map(values::get).toList();
        changedFields.clear();
        return entityData(changed);
    }

    private static List<EntityData<?>> entityData(Collection<Value> values) {
        List<EntityData<?>> result = new ArrayList<>(values.size());
        for (Value value : values) {
            result.add(value.toEntityData());
        }
        result.sort(java.util.Comparator.comparingInt(EntityData::getIndex));
        return Collections.unmodifiableList(result);
    }

    private ResolvedByteKey resolveByteKey(MetadataKey<Byte> key, byte mask) {
        Objects.requireNonNull(key, "key");
        if (mask == 0) {
            throw new IllegalArgumentException("Metadata flag mask cannot be zero");
        }
        MetadataField field = schema.require(key.fieldName());
        if (!"Byte".equals(field.dataType())) {
            throw new IllegalArgumentException(
                    "Metadata field '" + key.fieldName() + "' is not byte-backed in schema " + schema.version()
            );
        }
        EntityDataType<?> resolvedType = key.type(field.dataType());
        if (!EntityDataTypes.BYTE.equals(resolvedType)) {
            throw new IllegalArgumentException(
                    "Metadata field '" + key.fieldName() + "' is not byte-compatible"
            );
        }
        @SuppressWarnings("unchecked")
        EntityDataType<Byte> type = (EntityDataType<Byte>) resolvedType;
        return new ResolvedByteKey(field, type);
    }

    private byte explicitByteValue(ResolvedByteKey resolved) {
        Value value = values.get(resolved.field().fieldName());
        if (value == null) {
            return 0;
        }
        if (!resolved.type().equals(value.type()) || !(value.wireValue() instanceof Byte byteValue)) {
            throw new IllegalArgumentException(
                    "Metadata field '" + resolved.field().fieldName() + "' does not contain a byte value"
            );
        }
        return byteValue;
    }

    private record ResolvedByteKey(MetadataField field, EntityDataType<Byte> type) {
    }

    private record Value(
            int index,
            EntityDataType<?> type,
            Object wireValue,
            EntityDataType<?> logicalType,
            Object logicalValue
    ) {
        @SuppressWarnings({"rawtypes", "unchecked"})
        private EntityData<?> toEntityData() {
            return new EntityData(index, type, copy(wireValue));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T copy(T value) {
        if (value instanceof ItemStack itemStack) {
            return (T) itemStack.copy();
        }
        if (value instanceof NBTCompound compound) {
            return (T) compound.copy();
        }
        if (value instanceof Optional<?> optional) {
            return (T) optional.map(VirtualMetadata::copy);
        }
        if (value instanceof List<?> list) {
            return (T) list.stream().map(VirtualMetadata::copy).toList();
        }
        return value;
    }
}
