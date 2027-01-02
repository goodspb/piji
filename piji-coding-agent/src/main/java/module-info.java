/**
 * Coding agent SDK on top of piji-session: built-in file and shell tools, the system prompt and sessions.
 */
module com.goodspb.piji.coding {
    requires transitive com.goodspb.piji.session;
    requires static transitive org.jspecify;
    requires org.snakeyaml.engine;

    exports com.goodspb.piji.coding;
    exports com.goodspb.piji.coding.compaction;
    exports com.goodspb.piji.coding.extension;
    exports com.goodspb.piji.coding.resources;
    exports com.goodspb.piji.coding.session;
    exports com.goodspb.piji.coding.tools;

    // Extension jars declare their extensions as services (JVM only).
    uses com.goodspb.piji.coding.extension.PijiExtension;
}
