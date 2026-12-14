package site.jasoncai.assetwiki.domain;

public final class PermBit {
    public static final int DISCOVER_L0_L1 = 1;
    public static final int READ_L2_RAW = 2;
    public static final int WRITE_INGEST = 4;
    public static final int ADMIN_LINT = 8;
    public static final int READ_ALL = DISCOVER_L0_L1 | READ_L2_RAW;
    public static final int FULL_CONTROL = DISCOVER_L0_L1 | READ_L2_RAW | WRITE_INGEST | ADMIN_LINT;

    private PermBit() {
    }
}
