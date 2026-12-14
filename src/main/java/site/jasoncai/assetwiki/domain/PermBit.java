package site.jasoncai.assetwiki.domain;

/** 权限位掩码常量：可组合成 READ_ALL 和 FULL_CONTROL，不应写入数据库之外的值。 */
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
