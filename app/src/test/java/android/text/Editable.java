package android.text;

/** Only supplies the production constructor's unused empty Editable on the JVM. */
public interface Editable extends CharSequence {
    class Factory {
        public static Factory getInstance() { return new Factory(); }
        public Editable newEditable(CharSequence source) {
            return new Editable() {
                public int length() { return source.length(); }
                public char charAt(int index) { return source.charAt(index); }
                public CharSequence subSequence(int start, int end) { return source.subSequence(start, end); }
            };
        }
    }
}
