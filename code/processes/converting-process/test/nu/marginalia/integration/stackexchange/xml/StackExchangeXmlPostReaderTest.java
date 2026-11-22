package nu.marginalia.integration.stackexchange.xml;

import nu.marginalia.integration.stackexchange.model.StackExchangePost;
import org.junit.jupiter.api.Test;

import javax.xml.stream.XMLStreamException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class StackExchangeXmlPostReaderTest {
    @Test
    public void testAllScores() throws XMLStreamException {
        for (int score : new int[] { -1, 0, 1 }) {
            String xml = """
                    <posts>
                      <row Id="1" PostTypeId="1" CreationDate="2020-06-18T19:46:30.563" Score="%d" Title="Extract qcow2 image" Tags="&lt;linux&gt;&lt;qcow2&gt;" Body="&lt;p&gt;How can I extract my files?&lt;/p&gt;" />
                      <row Id="2" PostTypeId="2" ParentId="1" CreationDate="2020-06-18T23:38:18.180" Score="%d" Body="&lt;p&gt;Mount the image.&lt;/p&gt;" />
                    </posts>
                    """.formatted(score, score);

            var iter = StackExchangeXmlPostReader.iterator(new StringXmlTestEventReader(xml));

            assertEquals(new StackExchangePost("Extract qcow2 image", List.of("linux", "qcow2"),
                    2020, 1, null, 1, "<p>How can I extract my files?</p>"), iter.next());
            assertEquals(new StackExchangePost(null, List.of(),
                    2020, 2, 1, 2, "<p>Mount the image.</p>"), iter.next());
            assertFalse(iter.hasNext());
        }
    }

    @Test
    public void testOtherPostTypes() throws XMLStreamException {
        String xml = """
                <posts>
                  <row Id="1" PostTypeId="4" CreationDate="2020-06-18T19:46:30.563" Score="0" Body="Tag excerpt" />
                  <row Id="2" PostTypeId="5" CreationDate="2020-06-18T19:46:30.563" Score="0" Body="Tag wiki" />
                </posts>
                """;

        var iter = StackExchangeXmlPostReader.iterator(new StringXmlTestEventReader(xml));

        assertFalse(iter.hasNext());
    }

    @Test
    public void testSunnyDay() throws XMLStreamException {
        String xml = """
                <?xml version="1.0" encoding="utf-8"?>
                <posts>
                  <row Id="1" PostTypeId="1" AcceptedAnswerId="51" CreationDate="2016-01-12T18:45:19.963" Score="10" ViewCount="424" Body="&lt;p&gt;When I've printed an object I've had to choose between high resolution and quick prints.  What techniques or technologies can I use or deploy to speed up my high resolution prints?&lt;/p&gt;&#xA;" OwnerUserId="16" LastActivityDate="2017-10-31T02:31:08.560" Title="How to obtain high resolution prints in a shorter period of time?" Tags="&lt;resolution&gt;&lt;speed&gt;&lt;quality&gt;" AnswerCount="2" CommentCount="6" ContentLicense="CC BY-SA 3.0" />
                  <row Id="2" PostTypeId="1" AcceptedAnswerId="12" CreationDate="2016-01-12T18:45:51.287" Score="34" ViewCount="7377" Body="&lt;p&gt;I would like to buy a 3D printer, but I'm concerned about the health risks that are associated with its operation. Some groups of scientists say it can be &lt;a href=&quot;http://www.techworld.com/news/personal-tech/scientists-warn-of-3d-printing-health-effects-as-tech-hits-high-street-3460992/&quot;&gt;harmful&lt;/a&gt; for humans.&lt;/p&gt;&#xA;&#xA;&lt;p&gt;What do I need to consider before buying a 3D printer if I care about my health? Are there any safe printers?&lt;/p&gt;&#xA;" OwnerUserId="20" LastEditorUserId="334" LastEditDate="2016-11-15T16:16:11.163" LastActivityDate="2019-06-10T23:18:34.190" Title="Is 3D printing safe for your health?" Tags="&lt;print-material&gt;&lt;safety&gt;&lt;health&gt;" AnswerCount="4" CommentCount="1" ContentLicense="CC BY-SA 3.0" />
                  <row Id="12" PostTypeId="2" ParentId="2" CreationDate="2016-01-12T19:13:00.710" Score="23" Body="&lt;p&gt;There is very little information about safety available, as home 3D printers are relatively new. However, plastics such as ABS have a long history in making plastic products, and a study found..." />
                </posts>
                """;

        var iter = StackExchangeXmlPostReader.iterator(
                new StringXmlTestEventReader(xml)
        );

        while (iter.hasNext()) {
            var post = iter.next();
            System.out.println(post);
        }
    }

}