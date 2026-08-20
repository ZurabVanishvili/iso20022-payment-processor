package dev.payments.iso20022.outbox;

import dev.payments.iso20022.generated.pacs008.ActiveCurrencyAndAmount;
import dev.payments.iso20022.generated.pacs008.BranchAndFinancialInstitutionIdentification6;
import dev.payments.iso20022.generated.pacs008.CreditTransferTransaction43;
import dev.payments.iso20022.generated.pacs008.Document;
import dev.payments.iso20022.generated.pacs008.FIToFICustomerCreditTransferV09;
import dev.payments.iso20022.generated.pacs008.FinancialInstitutionIdentification18;
import dev.payments.iso20022.generated.pacs008.GroupHeader93;
import dev.payments.iso20022.generated.pacs008.ObjectFactory;
import dev.payments.iso20022.generated.pacs008.PartyIdentification135;
import dev.payments.iso20022.generated.pacs008.PaymentIdentification13;
import dev.payments.iso20022.generated.pacs008.PostalAddress24;
import dev.payments.iso20022.generated.pacs008.SettlementInstruction7;
import dev.payments.iso20022.generated.pain001.CreditTransferTransaction34;
import dev.payments.iso20022.generated.pain001.CustomerCreditTransferInitiationV09;
import dev.payments.iso20022.generated.pain001.PaymentInstruction30;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.GregorianCalendar;
import java.util.List;
import javax.xml.datatype.DatatypeConfigurationException;
import javax.xml.datatype.DatatypeFactory;
import javax.xml.datatype.XMLGregorianCalendar;
import org.springframework.stereotype.Component;

/**
 * Turns each {@code PmtInf} block of an accepted {@code pain.001} into one rendered
 * {@code pacs.008.001.09} document.
 *
 * <p>Not a field rename. {@code pain.001} is customer-to-bank and {@code pacs.008} bank-to-bank, so
 * the target needs values the source has no reason to carry. Everything synthesised here is
 * configuration or a documented derivation (ADR 0007); anything that can be neither makes the
 * instruction unmappable rather than defaulted.
 *
 * <p>Mapping runs <strong>once</strong>, before persistence, and the rendered documents are carried
 * into the ingest transaction - so the mappability check and the mapping cannot drift apart.
 *
 * <p><strong>Known limitation.</strong> Party mapping covers {@code Nm}, {@code CtryOfRes} and
 * {@code PstlAdr}, but not {@code Id} or {@code CtctDtls}: those are {@code Party38Choice} trees
 * whose faithful translation adds no signal here. A production mapper would carry them.
 */
@Component
public final class Pacs008Mapper {

    private static final int MAX_35_TEXT = 35;

    private final Pacs008Properties properties;
    private final Clock clock;
    private final JAXBContext jaxbContext;
    private final DatatypeFactory datatypeFactory;
    private final ObjectFactory objectFactory = new ObjectFactory();

    public Pacs008Mapper(Pacs008Properties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        try {
            this.jaxbContext = JAXBContext.newInstance(Document.class);
            this.datatypeFactory = DatatypeFactory.newInstance();
        } catch (JAXBException | DatatypeConfigurationException e) {
            throw new IllegalStateException("Could not initialise the pacs.008 mapper", e);
        }
    }

    /**
     * @return one rendered event per {@code PmtInf}, in document order
     * @throws UnmappableInstructionException listing every reason, so the client fixes the document
     *     once rather than one field per round trip
     */
    public List<MappedEvent> map(String msgId, CustomerCreditTransferInitiationV09 initiation) {
        List<UnmappableInstructionException.Unmappable> reasons = new ArrayList<>();
        List<MappedEvent> events = new ArrayList<>();

        List<PaymentInstruction30> paymentInstructions = initiation.getPmtInf();
        for (int i = 0; i < paymentInstructions.size(); i++) {
            PaymentInstruction30 pmtInf = paymentInstructions.get(i);
            String pmtInfPath = "/Document/CstmrCdtTrfInitn/PmtInf" + (i == 0 ? "" : "[" + (i + 1) + "]");

            Document pacs008 = mapOne(msgId, pmtInf, pmtInfPath, reasons);
            if (reasons.isEmpty()) {
                events.add(new MappedEvent(pmtInf.getPmtInfId(), render(pacs008)));
            }
        }

        if (!reasons.isEmpty()) {
            throw new UnmappableInstructionException(reasons);
        }
        return List.copyOf(events);
    }

    private Document mapOne(
            String msgId,
            PaymentInstruction30 pmtInf,
            String pmtInfPath,
            List<UnmappableInstructionException.Unmappable> reasons) {

        var transfer = new FIToFICustomerCreditTransferV09();
        transfer.setGrpHdr(groupHeader(msgId, pmtInf));

        List<CreditTransferTransaction34> transactions = pmtInf.getCdtTrfTxInf();
        for (int i = 0; i < transactions.size(); i++) {
            String txPath = pmtInfPath + "/CdtTrfTxInf" + (i == 0 ? "" : "[" + (i + 1) + "]");
            transfer.getCdtTrfTxInf().add(transaction(pmtInf, transactions.get(i), txPath, reasons));
        }

        var document = new Document();
        document.setFIToFICstmrCdtTrf(transfer);
        return document;
    }

    private GroupHeader93 groupHeader(String msgId, PaymentInstruction30 pmtInf) {
        var header = new GroupHeader93();

        // Derived, and stable across republishes: the relay may publish the same outbox row twice
        // (at-least-once), and both copies must carry the same bank-side reference.
        header.setMsgId(truncate(msgId + "-" + pmtInf.getPmtInfId()));
        header.setCreDtTm(now());
        header.setNbOfTxs(String.valueOf(pmtInf.getCdtTrfTxInf().size()));

        if (pmtInf.getReqdExctnDt() != null && pmtInf.getReqdExctnDt().getDt() != null) {
            header.setIntrBkSttlmDt(pmtInf.getReqdExctnDt().getDt());
        }

        var settlement = new SettlementInstruction7();
        settlement.setSttlmMtd(properties.settlementMethod());
        header.setSttlmInf(settlement);

        header.setInstgAgt(agentWithBic(properties.instructingAgentBic()));
        return header;
    }

    private CreditTransferTransaction43 transaction(
            PaymentInstruction30 pmtInf,
            CreditTransferTransaction34 source,
            String txPath,
            List<UnmappableInstructionException.Unmappable> reasons) {

        var target = new CreditTransferTransaction43();

        var paymentId = new PaymentIdentification13();
        paymentId.setInstrId(source.getPmtId().getInstrId());
        paymentId.setEndToEndId(source.getPmtId().getEndToEndId());
        paymentId.setUETR(source.getPmtId().getUETR());
        target.setPmtId(paymentId);

        // pain.001 offers InstdAmt or EqvtAmt. EqvtAmt is an amount in one currency to be paid in
        // another, which needs an FX rate. FX is out of scope, and inventing a rate is far worse
        // than refusing the instruction.
        if (source.getAmt() != null && source.getAmt().getInstdAmt() != null) {
            var amount = new ActiveCurrencyAndAmount();
            amount.setValue(source.getAmt().getInstdAmt().getValue());
            amount.setCcy(source.getAmt().getInstdAmt().getCcy());
            target.setIntrBkSttlmAmt(amount);
        } else {
            reasons.add(new UnmappableInstructionException.Unmappable(
                    txPath + "/Amt/InstdAmt",
                    "pacs.008 requires IntrBkSttlmAmt. Amt/EqvtAmt needs a currency conversion,"
                            + " and FX is out of scope for this service."));
        }

        target.setChrgBr(chargeBearer(pmtInf, source));

        target.setDbtr(party(pmtInf.getDbtr()));
        target.setDbtrAgt(agent(pmtInf.getDbtrAgt()));

        // Optional in pain.001, mandatory in pacs.008. Defaulting these would fabricate a creditor
        // agent - which in a real system routes money to the wrong bank.
        if (source.getCdtrAgt() != null) {
            target.setCdtrAgt(agent(source.getCdtrAgt()));
        } else {
            reasons.add(new UnmappableInstructionException.Unmappable(
                    txPath + "/CdtrAgt", "pacs.008 requires CdtrAgt, which is optional in pain.001 and absent here"));
        }

        if (source.getCdtr() != null) {
            target.setCdtr(party(source.getCdtr()));
        } else {
            reasons.add(new UnmappableInstructionException.Unmappable(
                    txPath + "/Cdtr", "pacs.008 requires Cdtr, which is optional in pain.001 and absent here"));
        }

        return target;
    }

    private dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code chargeBearer(
            PaymentInstruction30 pmtInf, CreditTransferTransaction34 source) {
        if (source.getChrgBr() != null) {
            return dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code.fromValue(
                    source.getChrgBr().value());
        }
        if (pmtInf.getChrgBr() != null) {
            return dev.payments.iso20022.generated.pacs008.ChargeBearerType1Code.fromValue(
                    pmtInf.getChrgBr().value());
        }
        return properties.defaultChargeBearer();
    }

    private static PartyIdentification135 party(dev.payments.iso20022.generated.pain001.PartyIdentification135 source) {
        if (source == null) {
            return null;
        }
        var target = new PartyIdentification135();
        target.setNm(source.getNm());
        target.setCtryOfRes(source.getCtryOfRes());
        target.setPstlAdr(postalAddress(source.getPstlAdr()));
        return target;
    }

    private static PostalAddress24 postalAddress(dev.payments.iso20022.generated.pain001.PostalAddress24 source) {
        if (source == null) {
            return null;
        }
        var target = new PostalAddress24();
        target.setDept(source.getDept());
        target.setSubDept(source.getSubDept());
        target.setStrtNm(source.getStrtNm());
        target.setBldgNb(source.getBldgNb());
        target.setBldgNm(source.getBldgNm());
        target.setFlr(source.getFlr());
        target.setPstBx(source.getPstBx());
        target.setRoom(source.getRoom());
        target.setPstCd(source.getPstCd());
        target.setTwnNm(source.getTwnNm());
        target.setTwnLctnNm(source.getTwnLctnNm());
        target.setDstrctNm(source.getDstrctNm());
        target.setCtrySubDvsn(source.getCtrySubDvsn());
        target.setCtry(source.getCtry());
        target.getAdrLine().addAll(source.getAdrLine());
        return target;
    }

    private static BranchAndFinancialInstitutionIdentification6 agent(
            dev.payments.iso20022.generated.pain001.BranchAndFinancialInstitutionIdentification6 source) {
        if (source == null) {
            return null;
        }
        var identification = new FinancialInstitutionIdentification18();
        var sourceId = source.getFinInstnId();
        identification.setBICFI(sourceId.getBICFI());
        identification.setLEI(sourceId.getLEI());
        identification.setNm(sourceId.getNm());
        identification.setPstlAdr(postalAddress(sourceId.getPstlAdr()));

        var target = new BranchAndFinancialInstitutionIdentification6();
        target.setFinInstnId(identification);
        return target;
    }

    private static BranchAndFinancialInstitutionIdentification6 agentWithBic(String bic) {
        var identification = new FinancialInstitutionIdentification18();
        identification.setBICFI(bic);
        var agent = new BranchAndFinancialInstitutionIdentification6();
        agent.setFinInstnId(identification);
        return agent;
    }

    private byte[] render(Document document) {
        try {
            Marshaller marshaller = jaxbContext.createMarshaller();
            marshaller.setProperty(Marshaller.JAXB_ENCODING, StandardCharsets.UTF_8.name());
            marshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, Boolean.FALSE);

            var out = new ByteArrayOutputStream();
            // The generated root type carries no @XmlRootElement, so the ObjectFactory's
            // JAXBElement wrapper supplies the element name and namespace.
            marshaller.marshal(objectFactory.createDocument(document), out);
            return out.toByteArray();
        } catch (JAXBException e) {
            throw new IllegalStateException("Could not render a pacs.008 document", e);
        }
    }

    private XMLGregorianCalendar now() {
        // Application clock, unlike next_attempt_at and received_at which must be database time:
        // CreDtTm is a document stamp, not an input to a decision, so skew cannot cause disagreement.
        return datatypeFactory.newXMLGregorianCalendar(GregorianCalendar.from(ZonedDateTime.now(clock)));
    }

    private static String truncate(String value) {
        return value.length() <= MAX_35_TEXT ? value : value.substring(0, MAX_35_TEXT);
    }

    /**
     * @param payload the rendered {@code pacs.008.001.09} document
     */
    public record MappedEvent(String pmtInfId, byte[] payload) {

        public MappedEvent {
            payload = payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }
}
