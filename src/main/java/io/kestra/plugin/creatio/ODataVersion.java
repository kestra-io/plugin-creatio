package io.kestra.plugin.creatio;

public enum ODataVersion {
    V4(new ODataV4Dialect()),
    V3(new ODataV3Dialect());

    private final ODataDialect dialect;

    ODataVersion(ODataDialect dialect) {
        this.dialect = dialect;
    }

    ODataDialect dialect() {
        return dialect;
    }
}
