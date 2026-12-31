package me.bluefunny.atelier.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

final class NbtFieldsTest {
    @Test
    void defaultsAndConditionalProbesDoNotFailAnOtherwiseValidDecode() {
        var data = new CompoundTag();
        data.putByte("count", (byte) 3);
        var probe = new NbtFields(data);
        assertEquals(3, probe.getInt("count"));
        assertFalse(probe.contains("CustomName", Tag.TAG_STRING));
        assertFalse(probe.contains("count", Tag.TAG_STRING));
        assertFalse(probe.getBoolean("enabled"));
        probe.getList("Items", Tag.TAG_COMPOUND);
        assertTrue(probe.decoded());

        var fields = probe.fields();
        assertEquals("int", fields.get("count").getAsString());
        assertEquals("string", fields.get("CustomName").getAsString());
        assertEquals("boolean", fields.get("enabled").getAsString());
        assertEquals("list<codec>", fields.get("Items").getAsString());
    }

    @Test
    void theParentReportsWrongNestedTypesAndIncompatibleListEntries() {
        var nested = new CompoundTag();
        nested.putString("size", "large");
        var data = new CompoundTag();
        data.put("child", nested);
        var probe = new NbtFields(data);
        probe.getCompound("child").getInt("size");
        assertFalse(probe.decoded());
        assertEquals("int", probe.fields().get("child.size").getAsString());

        var strings = new ListTag();
        strings.add(StringTag.valueOf("entry"));
        data.put("rows", strings);
        var other = new NbtFields(data);
        other.getList("rows", Tag.TAG_COMPOUND);
        assertFalse(other.decoded());
        assertEquals("list<compound>", other.fields().get("rows").getAsString());
    }

    @Test
    void hintsReportOmissionsAndStillRefineRecordedTypesAtTheLimit() {
        var probe = new NbtFields(new CompoundTag());
        for (int i = 0; i < 128; i++) {
            probe.get("field" + i);
        }
        assertFalse(probe.omitted());
        probe.getInt("field0");
        assertEquals("int", probe.fields().get("field0").getAsString());
        assertFalse(probe.omitted());
        probe.get("field128");
        assertTrue(probe.omitted());
        assertFalse(probe.fields().has("field128"));
    }
}
