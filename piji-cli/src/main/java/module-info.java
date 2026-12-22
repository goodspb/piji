/** The piji command line. Not a library: it exports nothing. */
module com.goodspb.piji.cli {
    requires com.goodspb.piji.coding;
    requires info.picocli;
    requires org.jline.reader;
    requires org.jline.terminal;
    requires static org.jspecify;

    // Extension jars declare their extensions as services (JVM distribution only).
    uses com.goodspb.piji.coding.extension.PijiExtension;
}
