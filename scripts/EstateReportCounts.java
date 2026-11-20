import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;

/** Count actual JUnit case records. Nested inherited methods can make Surefire's suite totals stale. */
class EstateReportCounts {
    public static void main(String[] args) throws Exception {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        long tests = 0, skipped = 0, failures = 0, errors = 0, reports = 0;
        try (var paths = Files.newDirectoryStream(Path.of(args[0]), "TEST-*.xml")) {
            for (Path path : paths) {
                reports++;
                try (var input = Files.newInputStream(path)) {
                    var reader = factory.createXMLStreamReader(input);
                    try {
                        var parents = new ArrayDeque<String>();
                        while (reader.hasNext()) {
                            int event = reader.next();
                            if (event == XMLStreamConstants.DTD)
                                throw new IllegalArgumentException("DTD is not permitted in a JUnit report");
                            if (event == XMLStreamConstants.START_ELEMENT) {
                                String name = reader.getLocalName();
                                if ("testcase".equals(name) && "testsuite".equals(parents.peek())) tests++;
                                if ("testcase".equals(parents.peek())) {
                                    if ("skipped".equals(name)) skipped++;
                                    if ("failure".equals(name)) failures++;
                                    if ("error".equals(name)) errors++;
                                }
                                parents.push(name);
                            } else if (event == XMLStreamConstants.END_ELEMENT) parents.pop();
                        }
                    } finally { reader.close(); }
                }
            }
        }
        if (reports == 0) throw new IllegalArgumentException("No JUnit XML reports found");
        System.out.println(tests + " " + skipped + " " + failures + " " + errors);
    }
}
