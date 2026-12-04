package uk.gov.hmcts.cp.cdk.jobmanager;

public final class TaskNames {

    public static final String GET_CASES_FOR_HEARING = "GET_CASES_FOR_HEARING";
    public static final String CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS = "CHECK_IDPC_AVAILABILITY_ALL_DEFENDANTS";
    public static final String RETRIEVE_MATERIAL_AND_UPLOAD = "RETRIEVE_MATERIAL_AND_UPLOAD";
    public static final String CHECK_INGESTION_STATUS_FOR_ALL_DEFENDANTS= "CHECK_INGESTION_STATUS_FOR_ALL_DEFENDANTS";
    public static final String CHECK_ALL_DOCUMENTS_INGESTION_STATUS = "CHECK_ALL_DOCUMENTS_INGESTION_STATUS";
    public static final String GENERATE_ANSWER_FOR_QUERY = "GENERATE_ANSWER_FOR_QUERY";
    public static final String CHECK_STATUS_OF_ANSWER_GENERATION = "CHECK_STATUS_OF_ANSWER_GENERATION";
    public static final String FETCH_DOCUMENTS_BATCH = "FETCH_DOCUMENTS_BATCH";
    public static final String AWAIT_DOCUMENT_FETCH_BATCHES = "AWAIT_DOCUMENT_FETCH_BATCHES";

    private TaskNames() {

    }
}
