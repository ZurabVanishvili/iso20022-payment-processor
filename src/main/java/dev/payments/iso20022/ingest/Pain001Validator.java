package dev.payments.iso20022.ingest;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerConfigurationException;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.sax.SAXResult;
import javax.xml.validation.ValidatorHandler;
import org.springframework.stereotype.Component;
import org.w3c.dom.Document;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.ErrorHandler;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Validates an already-parsed DOM against {@code pain.001.001.09}, reporting every violation with an
 * XPath.
 *
 * <p>The obvious implementation, {@code validator.validate(new DOMSource(dom))}, cannot do this: a
 * {@code SAXParseException} from a {@code DOMSource} carries line and column {@code -1} because a
 * DOM has no source positions. So the DOM is replayed as SAX events through a
 * {@link ValidatorHandler} with a path-tracking filter <em>upstream</em> of the validator - upstream
 * because the filter must have pushed the current element before the validator complains about it.
 *
 * <p>A tree walk over the object the caller already holds, so ADR 0005 still holds: no second parse.
 */
@Component
public final class Pain001Validator {

    private final Iso20022Schemas schemas;
    private final TransformerFactory transformerFactory;

    public Pain001Validator(Iso20022Schemas schemas) {
        this.schemas = schemas;
        this.transformerFactory = hardenedTransformerFactory();
    }

    public void validate(Document dom) {
        ValidatorHandler validatorHandler = schemas.newPain00100109ValidatorHandler();
        var collector = new CollectingErrorHandler();
        var pathTracker = new PathTrackingFilter(validatorHandler, collector);

        validatorHandler.setErrorHandler(collector);

        try {
            Transformer identity = transformerFactory.newTransformer();
            identity.transform(new DOMSource(dom), new SAXResult(pathTracker));
        } catch (TransformerException e) {
            // A fatal validation error surfaces here wrapped by the transformer. Anything the
            // collector saw is more informative than the wrapper, so prefer it.
            if (!collector.violations.isEmpty()) {
                throw new XsdValidationException(collector.violations);
            }
            throw new MalformedXmlException("Document could not be validated", e);
        }

        if (!collector.violations.isEmpty()) {
            throw new XsdValidationException(collector.violations);
        }
    }

    private static TransformerFactory hardenedTransformerFactory() {
        // A second JAXP factory, and therefore a second thing that resolves external references
        // unless told not to. ADR 0005 says hardening lives in one place; this is the exception,
        // and it is recorded there rather than left for a reviewer to find.
        TransformerFactory factory = TransformerFactory.newInstance();
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        } catch (TransformerConfigurationException | IllegalArgumentException e) {
            throw new IllegalStateException("Transformer factory does not support a required security setting", e);
        }
        return factory;
    }

    /**
     * Collects violations rather than throwing on the first one. Deliberately not the parser's
     * throwing handler: that is right for a parse, where the first fatal error means there is no
     * tree, and wrong here, where the caller wants the whole list.
     */
    private static final class CollectingErrorHandler implements ErrorHandler {

        private final List<XsdValidationException.Violation> violations = new ArrayList<>();
        private PathTrackingFilter pathSource;

        @Override
        public void warning(SAXParseException exception) {
            record(exception);
        }

        @Override
        public void error(SAXParseException exception) {
            record(exception);
        }

        @Override
        public void fatalError(SAXParseException exception) throws SAXException {
            record(exception);
            throw exception;
        }

        private void record(SAXParseException exception) {
            String xpath = pathSource == null ? "/" : pathSource.currentPath();
            violations.add(new XsdValidationException.Violation(xpath, exception.getMessage()));
        }
    }

    /**
     * Forwards SAX events to the validator while maintaining the current XPath. Sibling indices
     * follow the XPath convention - the second {@code PmtInf} is {@code /PmtInf[2]} - so a path is
     * directly usable against the submitted document.
     */
    private static final class PathTrackingFilter implements ContentHandler {

        private final ContentHandler delegate;
        private final Deque<String> path = new ArrayDeque<>();
        private final Deque<Map<String, Integer>> siblingCounts = new ArrayDeque<>();

        PathTrackingFilter(ContentHandler delegate, CollectingErrorHandler errorHandler) {
            this.delegate = delegate;
            this.siblingCounts.push(new HashMap<>());
            errorHandler.pathSource = this;
        }

        String currentPath() {
            if (path.isEmpty()) {
                return "/";
            }
            var builder = new StringBuilder();
            path.descendingIterator()
                    .forEachRemaining(step -> builder.append('/').append(step));
            return builder.toString();
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts) throws SAXException {
            int occurrence = siblingCounts.peek().merge(localName, 1, Integer::sum);
            path.push(occurrence == 1 ? localName : localName + "[" + occurrence + "]");
            siblingCounts.push(new HashMap<>());
            delegate.startElement(uri, localName, qName, atts);
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            // Forward first: the validator raises "missing mandatory child" while closing an
            // element, and that error belongs to the element still on the stack.
            delegate.endElement(uri, localName, qName);
            siblingCounts.pop();
            path.pop();
        }

        @Override
        public void setDocumentLocator(Locator locator) {
            delegate.setDocumentLocator(locator);
        }

        @Override
        public void startDocument() throws SAXException {
            delegate.startDocument();
        }

        @Override
        public void endDocument() throws SAXException {
            delegate.endDocument();
        }

        @Override
        public void startPrefixMapping(String prefix, String uri) throws SAXException {
            delegate.startPrefixMapping(prefix, uri);
        }

        @Override
        public void endPrefixMapping(String prefix) throws SAXException {
            delegate.endPrefixMapping(prefix);
        }

        @Override
        public void characters(char[] ch, int start, int length) throws SAXException {
            delegate.characters(ch, start, length);
        }

        @Override
        public void ignorableWhitespace(char[] ch, int start, int length) throws SAXException {
            delegate.ignorableWhitespace(ch, start, length);
        }

        @Override
        public void processingInstruction(String target, String data) throws SAXException {
            delegate.processingInstruction(target, data);
        }

        @Override
        public void skippedEntity(String name) throws SAXException {
            delegate.skippedEntity(name);
        }
    }
}
