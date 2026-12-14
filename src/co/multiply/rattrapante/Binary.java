package co.multiply.rattrapante;

import java.util.Arrays;

/** Detached Automerge bytes. The encoding of a document or change is separate. */
public final class Binary {
    private final byte[] data;

    public Binary(byte[] value) {
        data = value.clone();
    }

    public byte[] toByteArray() {
        return data.clone();
    }

    @Override public boolean equals(Object other) {
        return other instanceof Binary binary && Arrays.equals(data, binary.data);
    }

    @Override public int hashCode() {
        return Arrays.hashCode(data);
    }

    @Override public String toString() {
        return "Binary[" + data.length + " bytes]";
    }
}
