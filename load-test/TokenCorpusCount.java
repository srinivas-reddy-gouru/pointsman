// Counts the token corpus's strings with jtokkit, the gateway's own tokenizer library and version (gateway/pom.xml
// 1.1.0), using countTokensOrdinary exactly as TokenEstimator.count does. Offline: the cl100k_base vocabulary ships
// inside the jtokkit jar. Input on stdin: "<case>\t<index>\t<base64 utf-8>" lines (token-corpus.py emit-strings);
// output: "<case>\t<index>\t<tokens>". Run (single-file source, no build):
//   python3 load-test/token-corpus.py emit-strings | \
//     java -cp ~/.m2/repository/com/knuddels/jtokkit/1.1.0/jtokkit-1.1.0.jar load-test/TokenCorpusCount.java | \
//     python3 load-test/token-corpus.py freeze > load-test/token-corpus.expected.json
import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

public class TokenCorpusCount {
    public static void main(String[] args) throws Exception {
        Encoding cl100k = Encodings.newDefaultEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder();
        for (String line; (line = in.readLine()) != null; ) {
            if (line.isBlank()) continue;
            String[] f = line.split("\t", 3);
            String text = new String(Base64.getDecoder().decode(f[2]), StandardCharsets.UTF_8);
            out.append(f[0]).append('\t').append(f[1]).append('\t').append(cl100k.countTokensOrdinary(text)).append('\n');
        }
        System.out.print(out);
    }
}
