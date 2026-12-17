package com.ftcverificador;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.poi.ss.usermodel.BorderStyle;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FillPatternType;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.HorizontalAlignment;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.DefaultIndexedColorMap;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

public class SpreadsheetService {

    private static final String ACCOUNT_COLUMN = "Conta";
    private static final String TEST_NAME_COLUMN = "Test name (initial)";
    private static final String REPORT_SHEET_NAME = "Contas Encontradas";
    private static final String SCENARIO_SUMMARY_SHEET_NAME = "Resumo por Cenário";
    private static final String NOT_FOUND_SHEET_NAME = "CTs Não Encontrados";

    public static final String REPORT_FILE_NAME = "Relatorio_Processamento.xlsx";
    public static final String ACCESS_KEYS_TXT_FILE_NAME = "Chaves de acesso - Lote não identificado.txt";
    public static final String NO_SCENARIO_FOLDER_NAME = "Contas sem Cenário";

    private static final Pattern CT_PATTERN = Pattern.compile(
            "(?i)\\bCT\\s*(\\d{1,3})\\s*\\.\\s*(\\d{1,2})\\b"
    );

    private final Path xlsxPath;
    private final Path outputRootDir;
    private final Path reportPath;
    private final Path noScenarioDir;
    private final OptionalInt lote;
    private final LocalDate dataProcessamento;

    private final DataFormatter formatter = new DataFormatter();

    private final Map<String, List<AccountDestination>> accountIndex;
    private final Map<String, String> expectedScenariosByCt = new LinkedHashMap<>();
    private final Map<String, LinkedHashSet<String>> expectedAccountsByCt = new LinkedHashMap<>();
    private final Set<String> filledCtLabels = new LinkedHashSet<>();

    private final List<PendingCopy> pendingCopies = new ArrayList<>();
    private final Set<String> scheduledDestinationKeys = new LinkedHashSet<>();

    private final List<FoundAccountRecord> foundAccounts = new ArrayList<>();
    private final Set<String> foundAccountKeys = new LinkedHashSet<>();
    private final Set<String> foundRecordKeys = new LinkedHashSet<>();

    // Dados de todas as contas recebidas, independentemente da planilha.
    private final Map<String, String> receivedDisplayAccounts = new LinkedHashMap<>();
    private final Map<String, Map<Path, Integer>> receivedDanfesBySource = new LinkedHashMap<>();

    private final List<PendingNoScenarioCopy> pendingNoScenarioCopies = new ArrayList<>();
    private final Set<String> noScenarioAccountKeys = new LinkedHashSet<>();
    private final Map<String, Set<Path>> noScenarioSources = new HashMap<>();
    private final Map<String, String> noScenarioDisplayAccounts = new LinkedHashMap<>();
    private final LinkedHashMap<String, LinkedHashSet<String>> noScenarioAccessKeys = new LinkedHashMap<>();
    private final List<NoScenarioRecord> noScenarioRecords = new ArrayList<>();

    public SpreadsheetService(
            Path xlsxPath,
            Path outputRootDir
    ) throws IOException {
        this(xlsxPath, outputRootDir, OptionalInt.empty());
    }

    public SpreadsheetService(
            Path xlsxPath,
            Path outputRootDir,
            OptionalInt lote
    ) throws IOException {
        this(xlsxPath, outputRootDir, lote, LocalDate.now());
    }

    public SpreadsheetService(
            Path xlsxPath,
            Path outputRootDir,
            OptionalInt lote,
            LocalDate dataProcessamento
    ) throws IOException {

        if (outputRootDir == null) {
            throw new IllegalArgumentException(
                    "A pasta final não foi informada."
            );
        }

        this.lote = lote == null ? OptionalInt.empty() : lote;
        this.dataProcessamento = dataProcessamento == null
                ? LocalDate.now() : dataProcessamento;
        this.xlsxPath = xlsxPath == null ? null : xlsxPath.toAbsolutePath().normalize();
        this.outputRootDir = outputRootDir.toAbsolutePath().normalize();
        this.reportPath = this.outputRootDir.resolve(REPORT_FILE_NAME);
        this.noScenarioDir = this.outputRootDir.resolve(NO_SCENARIO_FOLDER_NAME);

        Files.createDirectories(this.outputRootDir);

        this.accountIndex = this.xlsxPath == null ? new HashMap<>() : loadAccountIndex();
    }

    public int markMatches(
            PdfContaDados dadosConta,
            Path pdfPath
    ) {

        if (dadosConta == null || pdfPath == null) {
            return 0;
        }

        Path normalizedPdfPath = pdfPath.toAbsolutePath().normalize();
        int matched = 0;

        for (String account : dadosConta.getContas()) {
            String accountKey = normalizeAccountForMatching(account);

            if (accountKey.isEmpty()) {
                continue;
            }

            receivedDisplayAccounts.putIfAbsent(accountKey, normalizeAccount(account));
            receivedDanfesBySource.computeIfAbsent(accountKey, ignored -> new LinkedHashMap<>())
                    .putIfAbsent(normalizedPdfPath, dadosConta.getChavesAcesso().size());

            List<AccountDestination> destinations = accountIndex.get(accountKey);

            if (destinations == null || destinations.isEmpty()) {

                noScenarioAccountKeys.add(accountKey);
                String displayAccount = noScenarioDisplayAccounts.computeIfAbsent(
                        accountKey, ignored -> normalizeAccount(account));
                addAccessKeys(
                        noScenarioAccessKeys.computeIfAbsent(
                                displayAccount, ignored -> new LinkedHashSet<>()),
                        dadosConta.getChavesAcesso()
                );
                if (noScenarioSources.computeIfAbsent(accountKey, ignored -> new LinkedHashSet<>()).add(normalizedPdfPath)) {
                    pendingNoScenarioCopies.add(
                            new PendingNoScenarioCopy(
                                    account,
                                    normalizedPdfPath,
                                    dadosConta.getChavesAcesso().size()
                            )
                    );
                }

                continue;
            }

            for (AccountDestination destination : destinations) {
                String destinationKey = accountKey
                        + "|"
                        + destination.targetDir
                                .toAbsolutePath()
                                .normalize()
                                .toString()
                                .toLowerCase(Locale.ROOT);

                if (!scheduledDestinationKeys.add(destinationKey)) {
                    continue;
                }

                pendingCopies.add(
                        new PendingCopy(
                                destination.testName,
                                destination.originalAccount,
                                normalizedPdfPath,
                                destination.targetDir,
                                dadosConta.getChavesAcesso()
                        )
                );

                matched++;
            }
        }

        return matched;
    }

    public void writeResults(
            XmlZipService xmlZipService,
            int pdfsAvaliados,
            int contasEncontradas,
            int danfesEncontradas
    ) throws IOException {

        foundAccounts.clear();
        foundAccountKeys.clear();
        foundRecordKeys.clear();
        noScenarioRecords.clear();

        copyMatchedFilesByTestName(xmlZipService);
        copyNoScenarioFiles();
        writeAccessKeysTxt();

        writeFoundAccountsReport(
                pdfsAvaliados,
                danfesEncontradas
        );
    }

    public void writeResults(
            XmlZipService xmlZipService
    ) throws IOException {
        writeResults(xmlZipService, 0, 0, 0);
    }

    private Map<String, List<AccountDestination>> loadAccountIndex()
            throws IOException {

        Map<String, List<AccountDestination>> index = new HashMap<>();

        try (
                FileInputStream input = new FileInputStream(xlsxPath.toFile());
                XSSFWorkbook workbook = new XSSFWorkbook(input)
        ) {
            Sheet sheet = workbook.getSheetAt(0);

            if (sheet == null) {
                throw new IllegalStateException(
                        "A primeira aba da planilha está vazia: " + xlsxPath
                );
            }

            Row header = sheet.getRow(0);

            if (header == null) {
                throw new IllegalStateException(
                        "A planilha não possui linha de cabeçalho."
                );
            }

            int accountColumn = findRequiredColumn(header, ACCOUNT_COLUMN);
            int testNameColumn = findRequiredColumn(header, TEST_NAME_COLUMN);

            for (int rowIndex = 1; rowIndex <= sheet.getLastRowNum(); rowIndex++) {
                Row row = sheet.getRow(rowIndex);

                if (row == null) {
                    continue;
                }

                String testName = formatter.formatCellValue(
                        row.getCell(testNameColumn)
                );

                testName = testName == null ? "" : testName.trim();

                if (testName.isBlank()) {
                    continue;
                }

                String scenarioFolderName = buildScenarioFolderName(testName);

                if (scenarioFolderName.isEmpty()) {
                    throw new IllegalStateException(
                            "A coluna \""
                                    + TEST_NAME_COLUMN
                                    + "\" está vazia na linha "
                                    + (rowIndex + 1)
                                    + "."
                    );
                }

                String ctLabel = extractCtLabel(testName);

                expectedScenariosByCt.putIfAbsent(
                        ctLabel,
                        scenarioFolderName
                );

                expectedAccountsByCt.computeIfAbsent(
                        ctLabel,
                        ignored -> new LinkedHashSet<>()
                );

                String accountCellValue = formatter.formatCellValue(
                        row.getCell(accountColumn)
                );

                List<String> accounts = extractAccounts(accountCellValue);

                if (accounts.isEmpty()) {
                    continue;
                }

                filledCtLabels.add(ctLabel);
                expectedAccountsByCt.get(ctLabel).addAll(accounts);

                Path targetDir = outputRootDir
                        .resolve(scenarioFolderName)
                        .normalize();

                for (String account : accounts) {
                    String accountKey = normalizeAccountForMatching(account);

                    if (accountKey.isEmpty()) {
                        continue;
                    }

                    List<AccountDestination> destinations = index.computeIfAbsent(
                            accountKey,
                            ignored -> new ArrayList<>()
                    );

                    boolean alreadyExists = false;

                    for (AccountDestination destination : destinations) {
                        if (destination.testName.equalsIgnoreCase(testName)
                                && destination.targetDir.equals(targetDir)) {
                            alreadyExists = true;
                            break;
                        }
                    }

                    if (!alreadyExists) {
                        destinations.add(
                                new AccountDestination(
                                        targetDir,
                                        account,
                                        testName
                                )
                        );
                    }
                }
            }
        }

        if (index.isEmpty()) {
            throw new IllegalStateException(
                    "Nenhuma conta válida foi encontrada na coluna \""
                            + ACCOUNT_COLUMN
                            + "\"."
            );
        }

        return index;
    }

    private List<String> extractAccounts(String rawValue) {
        List<String> accounts = new ArrayList<>();

        if (rawValue == null || rawValue.isBlank()) {
            return accounts;
        }

        for (String part : rawValue.split("\\R")) {
            String normalized = normalizeAccount(part);

            if (!normalized.isEmpty()) {
                accounts.add(normalized);
            }
        }

        return accounts;
    }

    private void copyMatchedFilesByTestName(
            XmlZipService xmlZipService
    ) throws IOException {

        for (PendingCopy pendingCopy : pendingCopies) {
            Path scenarioDir = pendingCopy.targetDir;
            Files.createDirectories(scenarioDir);

            String accountFolderName = normalizeFolderName(
                    pendingCopy.account
            );

            if (accountFolderName.isEmpty()) {
                accountFolderName = "CONTA_NAO_IDENTIFICADA";
            }

            Path accountDir = scenarioDir.resolve(accountFolderName);

            recreateDirectory(accountDir);

            String ctLabel = extractCtLabel(pendingCopy.testName);
            String pdfFileName = ctLabel + ".pdf";
            Path pdfTarget = accountDir.resolve(pdfFileName);

            Files.copy(
                    pendingCopy.sourcePath,
                    pdfTarget,
                    StandardCopyOption.REPLACE_EXISTING
            );

            /*
             * XML é opcional.
             *
             * Se o usuário informou o ZIP, copia os XMLs normalmente.
             * Se não informou, mantém apenas o PDF separado no cenário.
             */
            if (xmlZipService != null) {
                xmlZipService.copyXmlsForKeys(
                        pendingCopy.accessKeys,
                        accountDir,
                        pendingCopy.testName
                );
            }

            String reportPdfPath = accountFolderName
                    + "\\"
                    + pdfFileName;

            addFoundAccountRecord(
                    pendingCopy.testName,
                    pendingCopy.account,
                    reportPdfPath
            );
        }
    }

    private void writeAccessKeysTxt() throws IOException {
        Map<String, LinkedHashMap<String, LinkedHashSet<String>>>
                accessKeysByCtAndAccount = new LinkedHashMap<>();

        for (PendingCopy pendingCopy : pendingCopies) {
            String ctLabel = extractCtLabel(pendingCopy.testName);
            String account = normalizeAccount(pendingCopy.account);

            if (account.isEmpty()) {
                continue;
            }

            LinkedHashSet<String> keys = accessKeysByCtAndAccount
                    .computeIfAbsent(ctLabel, ignored -> new LinkedHashMap<>())
                    .computeIfAbsent(account, ignored -> new LinkedHashSet<>());

            addAccessKeys(keys, pendingCopy.accessKeys);
        }

        String fileName = lote.isPresent()
                ? "Chaves de acesso - Lote " + lote.getAsInt() + ".txt"
                : ACCESS_KEYS_TXT_FILE_NAME;

        Path txtPath = outputRootDir.resolve(fileName);
        List<String> ctLabels = new ArrayList<>(accessKeysByCtAndAccount.keySet());
        ctLabels.sort(String::compareToIgnoreCase);

        String separator = "=".repeat(79);
        StringBuilder content = new StringBuilder();

        for (String ctLabel : ctLabels) {
            appendAccessKeysSection(content, separator,
                    formatCtLabelForTxt(ctLabel), accessKeysByCtAndAccount.get(ctLabel));
        }

        // Contas sem CT sempre ficam depois dos blocos de CT.
        appendAccessKeysSection(content, separator,
                "Contas Sem CTs Associados", noScenarioAccessKeys);

        if (content.length() > 0) {
            content.append(separator).append(System.lineSeparator());
        }

        Files.writeString(txtPath, content.toString(), StandardCharsets.UTF_8);
    }

    private static void addAccessKeys(Set<String> keys, Set<String> rawKeys) {
        if (rawKeys == null) {
            return;
        }
        for (String rawKey : rawKeys) {
            if (rawKey == null) {
                continue;
            }
            String key = rawKey.replaceAll("\\D", "");
            if (key.length() == 44) {
                keys.add(key);
            }
        }
    }

    private static void appendAccessKeysSection(
            StringBuilder content,
            String separator,
            String title,
            Map<String, LinkedHashSet<String>> accounts
    ) {
        if (accounts.values().stream().noneMatch(keys -> !keys.isEmpty())) {
            return;
        }

        String line = System.lineSeparator();
        content.append(separator).append(line)
                .append(title).append(line)
                .append(separator).append(line).append(line);

        List<String> accountNumbers = new ArrayList<>(accounts.keySet());
        accountNumbers.sort(String::compareToIgnoreCase);

        for (String account : accountNumbers) {
            Set<String> keys = accounts.get(account);
            if (keys.isEmpty()) {
                continue;
            }
            content.append("CONTA: ").append(account).append(line);
            for (String key : keys) {
                content.append("NFCom").append(key).append(line);
            }
            content.append(line);
        }
    }

    private String formatCtLabelForTxt(
            String ctLabel
    ) {

        if (ctLabel == null || ctLabel.isBlank()) {
            return "";
        }

        return ctLabel.replaceFirst(
                "(?i)^CT\\s*",
                "CT "
        );
    }

    private void copyNoScenarioFiles() throws IOException {

        Files.createDirectories(noScenarioDir);

        for (PendingNoScenarioCopy pendingCopy : pendingNoScenarioCopies) {

            String accountFileName =
                    normalizeAccount(pendingCopy.account);

            if (accountFileName.isEmpty()) {
                continue;
            }

            String finalPdfName =
                    accountFileName + ".pdf";

            Path pdfTarget =
                    noScenarioDir.resolve(finalPdfName);

            int suffix = 2;
            while (Files.exists(pdfTarget)) {
                finalPdfName = accountFileName + "_" + suffix++ + ".pdf";
                pdfTarget = noScenarioDir.resolve(finalPdfName);
            }
            Files.copy(pendingCopy.sourcePath, pdfTarget);

            String originalPdfName =
                    pendingCopy.sourcePath.getFileName() == null
                            ? ""
                            : pendingCopy.sourcePath.getFileName().toString();

            noScenarioRecords.add(
                    new NoScenarioRecord(
                            pendingCopy.account,
                            finalPdfName,
                            originalPdfName,
                            pendingCopy.danfeCount
                    )
            );
        }
    }

    private void recreateDirectory(Path directory) throws IOException {
        if (Files.exists(directory)) {
            try (Stream<Path> stream = Files.walk(directory)) {
                List<Path> paths = stream
                        .sorted((left, right) -> right.compareTo(left))
                        .toList();

                for (Path path : paths) {
                    Files.deleteIfExists(path);
                }
            }
        }

        Files.createDirectories(directory);
    }

    private void addFoundAccountRecord(
            String testName,
            String account,
            String pdfFileName
    ) {
        String accountKey = normalizeAccountForMatching(account);

        if (accountKey.isEmpty()) {
            return;
        }

        foundAccountKeys.add(accountKey);

        String ctLabel = extractCtLabel(testName);
        String recordKey = accountKey + "|" + ctLabel;

        if (!foundRecordKeys.add(recordKey)) {
            return;
        }

        foundAccounts.add(
                new FoundAccountRecord(
                        testName,
                        account,
                        pdfFileName
                )
        );
    }

    private void writeFoundAccountsReport(
            int pdfsAvaliados,
            int danfesEncontradas
    ) throws IOException {

        Files.createDirectories(outputRootDir);

        int totalContasPlanilha = getTotalExpectedAccountsCount();
        int contasEncontradas = getFoundAccountsCount();
        int contasNaoEncontradas = Math.max(
                totalContasPlanilha - contasEncontradas,
                0
        );

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            createSummarySheet(
                    workbook,
                    pdfsAvaliados,
                    danfesEncontradas,
                    contasEncontradas,
                    contasNaoEncontradas,
                    getNoScenarioAccountsCount(),
                    totalContasPlanilha
            );

            createAccountsSheet(workbook, foundAccounts);
            createScenarioSummarySheet(workbook, foundAccounts);
            createNotFoundCtSheet(workbook, foundAccounts);
            workbook.setActiveSheet(0);

            try (OutputStream output = Files.newOutputStream(reportPath)) {
                workbook.write(output);
            }
        }
    }

    private record AccountReportRow(
            String account, String ct, int danfeCount, String scenario
    ) {}

    private int receivedDanfeCount(String accountKey) {
        return receivedDanfesBySource.getOrDefault(accountKey, Map.of())
                .values().stream().mapToInt(Integer::intValue).sum();
    }

    private List<AccountReportRow> buildUnifiedAccountRows(List<FoundAccountRecord> records) {
        List<AccountReportRow> rows = new ArrayList<>();

        for (FoundAccountRecord record : records) {
            String accountKey = normalizeAccountForMatching(record.account);
            String account = receivedDisplayAccounts.getOrDefault(
                    accountKey, normalizeAccount(record.account));
            rows.add(new AccountReportRow(account, formatCtLabelForTxt(extractCtLabel(record.testName)),
                    receivedDanfeCount(accountKey), record.testName));
        }

        // Uma linha por conta sem CT, mesmo quando há vários PDFs.
        Set<String> accountsWithoutCt = new LinkedHashSet<>();
        for (NoScenarioRecord record : noScenarioRecords) {
            accountsWithoutCt.add(normalizeAccountForMatching(record.account));
        }

        for (String key : accountsWithoutCt) {
            rows.add(new AccountReportRow(receivedDisplayAccounts.getOrDefault(key, key),
                    "Sem CT", receivedDanfeCount(key), ""));
        }

        rows.sort(Comparator.comparing(AccountReportRow::account)
                .thenComparing(AccountReportRow::ct));
        return rows;
    }

    private void createAccountsSheet(
            XSSFWorkbook workbook,
            List<FoundAccountRecord> records
    ) {
        Sheet sheet = workbook.createSheet(REPORT_SHEET_NAME);
        sheet.setDisplayGridlines(false);
        sheet.setZoom(90);
        sheet.setDefaultRowHeightInPoints(22);

        CellStyle headerStyle = createHeaderStyle(workbook);
        CellStyle normalStyle = createNormalStyle(workbook);

        CellStyle alternateStyle = workbook.createCellStyle();
        alternateStyle.cloneStyleFrom(normalStyle);
        setReportFill(alternateStyle, 0xF4F5F7);

        CellStyle centeredStyle = workbook.createCellStyle();
        centeredStyle.cloneStyleFrom(normalStyle);
        centeredStyle.setAlignment(HorizontalAlignment.CENTER);

        CellStyle alternateCenteredStyle = workbook.createCellStyle();
        alternateCenteredStyle.cloneStyleFrom(alternateStyle);
        alternateCenteredStyle.setAlignment(HorizontalAlignment.CENTER);

        CellStyle noCtStyle = workbook.createCellStyle();
        noCtStyle.cloneStyleFrom(centeredStyle);
        setReportFill(noCtStyle, 0xFDE8E8);
        Font noCtFont = workbook.createFont();
        noCtFont.setBold(true);
        noCtFont.setColor(IndexedColors.DARK_RED.getIndex());
        noCtFont.setFontHeightInPoints((short) 10);
        noCtStyle.setFont(noCtFont);

        Row header = sheet.createRow(0);
        header.setHeightInPoints(32);
        String[] headers = {"Conta", "CT", "DANFEs da conta", "Caso de Teste"};
        for (int i = 0; i < headers.length; i++) {
            createTextCell(header, i, headers[i], headerStyle);
        }

        int rowIndex = 1;
        for (AccountReportRow record : buildUnifiedAccountRows(records)) {
            Row row = sheet.createRow(rowIndex);
            boolean alternate = rowIndex % 2 == 0;
            CellStyle textStyle = alternate ? alternateStyle : normalStyle;
            CellStyle centered = alternate ? alternateCenteredStyle : centeredStyle;

            // A conta é texto para preservar zeros à esquerda.
            createTextCell(row, 0, record.account(), centered);
            createTextCell(row, 1, record.ct(), "Sem CT".equals(record.ct()) ? noCtStyle : centered);

            Cell danfes = row.createCell(2);
            danfes.setCellValue(record.danfeCount());
            danfes.setCellStyle(centered);

            createTextCell(row, 3, record.scenario(), textStyle);

            int lines = estimateLines(record.scenario(), 65);
            row.setHeightInPoints(Math.min(390, Math.max(24, lines * 15f + 5)));
            rowIndex++;
        }

        sheet.setColumnWidth(0, 24 * 256);
        sheet.setColumnWidth(1, 15 * 256);
        sheet.setColumnWidth(2, 19 * 256);
        sheet.setColumnWidth(3, 70 * 256);
        sheet.createFreezePane(2, 1);
        sheet.setAutoFilter(new CellRangeAddress(0, Math.max(1, rowIndex - 1), 0, 3));
    }

    private void createNotFoundCtSheet(
            XSSFWorkbook workbook,
            List<FoundAccountRecord> records
    ) {

        Sheet sheet = workbook.createSheet(NOT_FOUND_SHEET_NAME);
        sheet.setDisplayGridlines(false);
        sheet.setDefaultRowHeightInPoints(20);
        sheet.setZoom(90);

        CellStyle headerStyle = createHeaderStyle(workbook);
        CellStyle normalStyle = createNormalStyle(workbook);

        CellStyle centeredStyle = workbook.createCellStyle();
        centeredStyle.cloneStyleFrom(normalStyle);
        centeredStyle.setAlignment(HorizontalAlignment.CENTER);

        CellStyle alternateStyle = workbook.createCellStyle();
        alternateStyle.cloneStyleFrom(normalStyle);
        setReportFill(alternateStyle, 0xF4F5F7);

        CellStyle alternateCenteredStyle = workbook.createCellStyle();
        alternateCenteredStyle.cloneStyleFrom(alternateStyle);
        alternateCenteredStyle.setAlignment(
                HorizontalAlignment.CENTER
        );

        Row headerRow = sheet.createRow(0);
        headerRow.setHeightInPoints(30);

        String[] headers = {
                "CT",
                "Cenário",
                "Contas Selecionadas"
        };

        for (int column = 0; column < headers.length; column++) {
            Cell cell = headerRow.createCell(column);
            cell.setCellValue(headers[column]);
            cell.setCellStyle(headerStyle);
        }

        Set<String> foundCts = new LinkedHashSet<>();

        for (FoundAccountRecord record : records) {
            if (record.testName == null || record.testName.isBlank()) {
                continue;
            }

            Matcher matcher = CT_PATTERN.matcher(record.testName);

            if (!matcher.find()) {
                continue;
            }

            int mainNumber = Integer.parseInt(matcher.group(1));
            int subNumber = Integer.parseInt(matcher.group(2));

            String ctLabel = String.format(
                    Locale.ROOT,
                    "CT%03d.%02d",
                    mainNumber,
                    subNumber
            );

            foundCts.add(ctLabel);
        }

        int rowIndex = 1;

        for (
                Map.Entry<String, String> entry :
                        expectedScenariosByCt.entrySet()
        ) {
            String ctLabel = entry.getKey();

            if (foundCts.contains(ctLabel)) {
                continue;
            }

            Row row = sheet.createRow(rowIndex);
            boolean alternate = rowIndex % 2 == 0;

            CellStyle textStyle = alternate
                    ? alternateStyle
                    : normalStyle;

            CellStyle ctStyle = alternate
                    ? alternateCenteredStyle
                    : centeredStyle;

            createTextCell(
                    row,
                    0,
                    ctLabel,
                    ctStyle
            );

            createTextCell(
                    row,
                    1,
                    entry.getValue(),
                    textStyle
            );

            LinkedHashSet<String> accounts = expectedAccountsByCt.getOrDefault(
                    ctLabel,
                    new LinkedHashSet<>()
            );

            String accountsText = String.join(
                    System.lineSeparator(),
                    accounts
            );

            createTextCell(
                    row,
                    2,
                    accountsText,
                    textStyle
            );

            int accountLines = Math.max(accounts.size(), 1);
            int scenarioLines = estimateLines(entry.getValue(), 65);

            row.setHeightInPoints(
                    Math.max(
                            27,
                            Math.max(accountLines, scenarioLines) * 15f
                    )
            );

            rowIndex++;
        }

        sheet.setColumnWidth(0, 16 * 256);
        sheet.setColumnWidth(1, 75 * 256);
        sheet.setColumnWidth(2, 28 * 256);
        sheet.createFreezePane(0, 1);

        if (rowIndex > 1) {
            sheet.setAutoFilter(
                    new CellRangeAddress(
                            0,
                            rowIndex - 1,
                            0,
                            2
                    )
            );
        }
    }

    private void createScenarioSummarySheet(
            XSSFWorkbook workbook,
            List<FoundAccountRecord> records
    ) throws IOException {

        Sheet sheet = workbook.createSheet(
                SCENARIO_SUMMARY_SHEET_NAME
        );

        sheet.setDisplayGridlines(false);
        sheet.setDefaultRowHeightInPoints(20);
        sheet.setZoom(90);

        CellStyle headerStyle = createHeaderStyle(workbook);
        CellStyle normalStyle = createNormalStyle(workbook);

        CellStyle centeredStyle = workbook.createCellStyle();
        centeredStyle.cloneStyleFrom(normalStyle);
        centeredStyle.setAlignment(HorizontalAlignment.CENTER);

        CellStyle alternateStyle = workbook.createCellStyle();
        alternateStyle.cloneStyleFrom(normalStyle);
        setReportFill(alternateStyle, 0xF4F5F7);

        CellStyle alternateCenteredStyle = workbook.createCellStyle();
        alternateCenteredStyle.cloneStyleFrom(alternateStyle);
        alternateCenteredStyle.setAlignment(
                HorizontalAlignment.CENTER
        );

        Row headerRow = sheet.createRow(0);
        headerRow.setHeightInPoints(30);

        String[] headers = {
                "Cenário",
                "Qtd. Contas",
                "Conta",
                "Qtd. XMLs"
        };

        for (int column = 0; column < headers.length; column++) {
            Cell cell = headerRow.createCell(column);
            cell.setCellValue(headers[column]);
            cell.setCellStyle(headerStyle);
        }

        Map<String, LinkedHashMap<String, String>> accountsByScenario =
                new LinkedHashMap<>();

        for (FoundAccountRecord record : records) {
            String scenarioFolderName = buildScenarioFolderName(
                    record.testName
            );

            if (scenarioFolderName.isBlank()) {
                scenarioFolderName = record.testName == null
                        ? ""
                        : record.testName.trim();
            }

            String accountKey = normalizeAccountForMatching(
                    record.account
            );

            if (scenarioFolderName.isBlank() || accountKey.isEmpty()) {
                continue;
            }

            accountsByScenario
                    .computeIfAbsent(
                            scenarioFolderName,
                            ignored -> new LinkedHashMap<>()
                    )
                    .putIfAbsent(
                            accountKey,
                            record.account
                    );
        }

        int rowIndex = 1;

        for (
                Map.Entry<String, LinkedHashMap<String, String>> scenarioEntry :
                        accountsByScenario.entrySet()
        ) {
            String scenarioName = scenarioEntry.getKey();
            LinkedHashMap<String, String> accounts =
                    scenarioEntry.getValue();

            int accountCount = accounts.size();

            for (String account : accounts.values()) {
                Row row = sheet.createRow(rowIndex);
                boolean alternate = rowIndex % 2 == 0;

                CellStyle textStyle = alternate
                        ? alternateStyle
                        : normalStyle;

                CellStyle numberStyle = alternate
                        ? alternateCenteredStyle
                        : centeredStyle;

                int xmlCount = countXmlFilesForAccount(
                        scenarioName,
                        account
                );

                createTextCell(
                        row,
                        0,
                        scenarioName,
                        textStyle
                );

                Cell accountCountCell = row.createCell(1);
                accountCountCell.setCellValue(accountCount);
                accountCountCell.setCellStyle(numberStyle);

                createTextCell(
                        row,
                        2,
                        account,
                        numberStyle
                );

                Cell xmlCountCell = row.createCell(3);
                xmlCountCell.setCellValue(xmlCount);
                xmlCountCell.setCellStyle(numberStyle);

                int estimatedLines = estimateLines(
                        scenarioName,
                        55
                );

                row.setHeightInPoints(
                        Math.max(27, estimatedLines * 15f)
                );

                rowIndex++;
            }
        }

        sheet.setColumnWidth(0, 58 * 256);
        sheet.setColumnWidth(1, 16 * 256);
        sheet.setColumnWidth(2, 24 * 256);
        sheet.setColumnWidth(3, 16 * 256);
        sheet.createFreezePane(0, 1);

        if (rowIndex > 1) {
            sheet.setAutoFilter(
                    new CellRangeAddress(
                            0,
                            rowIndex - 1,
                            0,
                            3
                    )
            );
        }
    }

    private int countXmlFilesForAccount(
            String scenarioFolderName,
            String account
    ) throws IOException {

        String accountFolderName = normalizeFolderName(account);

        if (scenarioFolderName == null
                || scenarioFolderName.isBlank()
                || accountFolderName.isBlank()) {
            return 0;
        }

        Path accountDir = outputRootDir
                .resolve(scenarioFolderName)
                .resolve(accountFolderName)
                .normalize();

        if (!Files.isDirectory(accountDir)) {
            return 0;
        }

        try (Stream<Path> stream = Files.walk(accountDir)) {
            long count = stream
                    .filter(Files::isRegularFile)
                    .filter(path ->
                            path.getFileName()
                                    .toString()
                                    .toLowerCase(Locale.ROOT)
                                    .endsWith(".xml")
                    )
                    .count();

            return count > Integer.MAX_VALUE
                    ? Integer.MAX_VALUE
                    : (int) count;
        }
    }

    private record SummaryMetric(String section, String label, Object value, String description) {}

    private List<SummaryMetric> buildSummaryMetrics(
            int pdfsAvaliados, int danfesEncontradas, int contasEncontradas,
            int contasNaoEncontradas, int contasSemCenario, int totalContasPlanilha
    ) {
        boolean hasSpreadsheet = xlsxPath != null;
        String identification = "Identificação da execução";
        String received = "Recebimento dos PDFs";
        String matching = "Cruzamento com a planilha";
        String scenarios = "CTs cadastrados na planilha";
        String notApplicable = "Não se aplica";

        return List.of(
                new SummaryMetric(identification, "Data de processamento",
                        dataProcessamento.format(DateTimeFormatter.ofPattern("dd/MM/yyyy", Locale.ROOT)),
                        "Data em que a automação iniciou esta execução."),
                new SummaryMetric(identification, "Lote",
                        lote.isPresent() ? lote.getAsInt() : "Não identificado",
                        "Número do lote extraído do nome do ZIP recebido."),
                new SummaryMetric(identification, "Modo de processamento",
                        hasSpreadsheet ? "Com planilha" : "Sem planilha",
                        "Indica se foi fornecida uma planilha para associar contas aos CTs."),

                new SummaryMetric(received, "PDFs avaliados", pdfsAvaliados,
                        "Quantidade de arquivos PDF lidos, inclusive os que não possuem uma conta identificada."),
                new SummaryMetric(received, "DANFEs encontradas", danfesEncontradas,
                        "Quantidade total de DANFEs identificadas nos PDFs, com base nas chaves de acesso extraídas."),
                new SummaryMetric(received, "Total de contas recebidas", receivedDisplayAccounts.size(),
                        "Contas diferentes identificadas nos PDFs, com ou sem CT. Uma conta presente em vários PDFs é contada uma única vez."),
                new SummaryMetric(received, "Contas sem CT associado", contasSemCenario,
                        hasSpreadsheet
                                ? "Contas recebidas que não possuem uma associação com CT na planilha fornecida."
                                : "Todas as contas recebidas, pois não foi fornecida uma planilha para associação aos CTs."),

                new SummaryMetric(matching, "Total de contas na planilha",
                        hasSpreadsheet ? totalContasPlanilha : notApplicable,
                        "Contas diferentes informadas na planilha de cenários, sem considerar repetições."),
                new SummaryMetric(matching, "Contas da planilha encontradas",
                        hasSpreadsheet ? contasEncontradas : notApplicable,
                        "Contas da planilha que também foram identificadas nos PDFs recebidos, sem duplicidade."),
                new SummaryMetric(matching, "Contas da planilha não encontradas",
                        hasSpreadsheet ? contasNaoEncontradas : notApplicable,
                        "Contas esperadas na planilha que não foram identificadas em nenhum PDF recebido."),

                new SummaryMetric(scenarios, "Total de CTs",
                        hasSpreadsheet ? getTotalCtCount() : notApplicable,
                        "Quantidade de CTs diferentes cadastrados na planilha de cenários."),
                new SummaryMetric(scenarios, "CTs com contas informadas",
                        hasSpreadsheet ? getFilledCtCount() : notApplicable,
                        "CTs que possuem pelo menos uma conta informada na planilha, mesmo que seu PDF ainda não tenha sido recebido."),
                new SummaryMetric(scenarios, "CTs sem contas informadas",
                        hasSpreadsheet ? getUnfilledCtCount() : notApplicable,
                        "CTs cadastrados na planilha que não possuem nenhuma conta informada.")
        );
    }

    private void createSummarySheet(
            XSSFWorkbook workbook,
            int pdfsAvaliados,
            int danfesEncontradas,
            int contasEncontradas,
            int contasNaoEncontradas,
            int contasSemCenario,
            int totalContasPlanilha
    ) {
        Sheet sheet = workbook.createSheet("Resumo");
        sheet.setDisplayGridlines(false);
        sheet.setZoom(90);
        sheet.setColumnWidth(0, 43 * 256);
        sheet.setColumnWidth(1, 23 * 256);
        sheet.setColumnWidth(2, 78 * 256);

        CellStyle titleStyle = workbook.createCellStyle();
        setReportFill(titleStyle, 0xA51D38);
        titleStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        titleStyle.setAlignment(HorizontalAlignment.LEFT);
        titleStyle.setIndention((short) 1);
        Font titleFont = workbook.createFont();
        titleFont.setBold(true);
        titleFont.setColor(IndexedColors.WHITE.getIndex());
        titleFont.setFontHeightInPoints((short) 16);
        titleStyle.setFont(titleFont);

        CellStyle sectionStyle = workbook.createCellStyle();
        setReportFill(sectionStyle, 0xFDE8E8);
        sectionStyle.setVerticalAlignment(VerticalAlignment.CENTER);
        sectionStyle.setIndention((short) 1);
        Font sectionFont = workbook.createFont();
        sectionFont.setBold(true);
        sectionFont.setColor(IndexedColors.DARK_RED.getIndex());
        sectionFont.setFontHeightInPoints((short) 11);
        sectionStyle.setFont(sectionFont);

        CellStyle labelStyle = workbook.createCellStyle();
        labelStyle.cloneStyleFrom(createNormalStyle(workbook));
        labelStyle.setIndention((short) 1);
        Font labelFont = workbook.createFont();
        labelFont.setBold(true);
        labelFont.setColor(IndexedColors.GREY_80_PERCENT.getIndex());
        labelFont.setFontHeightInPoints((short) 11);
        labelStyle.setFont(labelFont);

        CellStyle valueStyle = workbook.createCellStyle();
        valueStyle.cloneStyleFrom(createNormalStyle(workbook));
        valueStyle.setAlignment(HorizontalAlignment.CENTER);
        valueStyle.setDataFormat(workbook.createDataFormat().getFormat("#,##0"));
        Font valueFont = workbook.createFont();
        valueFont.setBold(true);
        valueFont.setColor(IndexedColors.DARK_RED.getIndex());
        valueFont.setFontHeightInPoints((short) 14);
        valueStyle.setFont(valueFont);

        CellStyle textValueStyle = workbook.createCellStyle();
        textValueStyle.cloneStyleFrom(valueStyle);
        Font textValueFont = workbook.createFont();
        textValueFont.setBold(true);
        textValueFont.setColor(IndexedColors.GREY_80_PERCENT.getIndex());
        textValueFont.setFontHeightInPoints((short) 11);
        textValueStyle.setFont(textValueFont);

        CellStyle detailStyle = createNormalStyle(workbook);
        detailStyle.setIndention((short) 1);
        CellStyle alternateLabelStyle = workbook.createCellStyle();
        alternateLabelStyle.cloneStyleFrom(labelStyle);
        setReportFill(alternateLabelStyle, 0xF4F5F7);
        CellStyle alternateValueStyle = workbook.createCellStyle();
        alternateValueStyle.cloneStyleFrom(valueStyle);
        setReportFill(alternateValueStyle, 0xF4F5F7);
        CellStyle alternateTextValueStyle = workbook.createCellStyle();
        alternateTextValueStyle.cloneStyleFrom(textValueStyle);
        setReportFill(alternateTextValueStyle, 0xF4F5F7);
        CellStyle alternateDetailStyle = workbook.createCellStyle();
        alternateDetailStyle.cloneStyleFrom(detailStyle);
        setReportFill(alternateDetailStyle, 0xF4F5F7);

        createSummaryBand(sheet, 0, "Resumo do processamento NFCOM", titleStyle, 38);
        Row header = sheet.createRow(1);
        header.setHeightInPoints(27);
        CellStyle headerStyle = createHeaderStyle(workbook);
        createTextCell(header, 0, "Indicador", headerStyle);
        createTextCell(header, 1, "Resultado", headerStyle);
        createTextCell(header, 2, "O que significa", headerStyle);

        int rowIndex = 2;
        int metricIndex = 0;
        String currentSection = "";
        for (SummaryMetric metric : buildSummaryMetrics(pdfsAvaliados, danfesEncontradas,
                contasEncontradas, contasNaoEncontradas, contasSemCenario, totalContasPlanilha)) {
            if (!currentSection.equals(metric.section())) {
                currentSection = metric.section();
                createSummaryBand(sheet, rowIndex++, currentSection, sectionStyle, 25);
                metricIndex = 0;
            }

            Row row = sheet.createRow(rowIndex++);
            boolean alternate = metricIndex++ % 2 != 0;
            int lines = Math.max(estimateLines(metric.label(), 39),
                    estimateLines(metric.description(), 72));
            row.setHeightInPoints(Math.max(30, lines * 15f + 9));

            createTextCell(row, 0, metric.label(), alternate ? alternateLabelStyle : labelStyle);
            Cell valueCell = row.createCell(1);
            if (metric.value() instanceof Number number) {
                valueCell.setCellValue(number.doubleValue());
                valueCell.setCellStyle(alternate ? alternateValueStyle : valueStyle);
            } else {
                valueCell.setCellValue(String.valueOf(metric.value()));
                valueCell.setCellStyle(alternate ? alternateTextValueStyle : textValueStyle);
            }
            createTextCell(row, 2, metric.description(), alternate ? alternateDetailStyle : detailStyle);
        }

        CellStyle noteStyle = workbook.createCellStyle();
        noteStyle.cloneStyleFrom(detailStyle);
        setReportFill(noteStyle, 0xF4F5F7);
        String note = (xlsxPath == null
                ? "Não se aplica: nenhuma planilha de cenários foi fornecida. "
                : "")
                + "Na aba Contas Encontradas, uma conta ligada a vários CTs aparece em cada associação. "
                + "A quantidade de DANFEs da conta se repete nessas linhas; utilize o total deste resumo.";
        createSummaryBand(sheet, rowIndex + 1, note, noteStyle,
                Math.max(38, estimateLines(note, 125) * 15 + 9));

        sheet.createFreezePane(0, 2);
    }

    private void createSummaryBand(Sheet sheet, int rowIndex, String text, CellStyle style, float height) {
        Row row = sheet.createRow(rowIndex);
        row.setHeightInPoints(height);
        createTextCell(row, 0, text, style);
        createTextCell(row, 1, "", style);
        createTextCell(row, 2, "", style);
        sheet.addMergedRegion(new CellRangeAddress(rowIndex, rowIndex, 0, 2));
    }

    private static void setReportFill(CellStyle style, int rgb) {
        XSSFColor color = new XSSFColor(
                new byte[]{(byte) (rgb >> 16), (byte) (rgb >> 8), (byte) rgb},
                new DefaultIndexedColorMap());
        ((XSSFCellStyle) style).setFillForegroundColor(color);
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    }

    private CellStyle createHeaderStyle(
            XSSFWorkbook workbook
    ) {
        CellStyle style = workbook.createCellStyle();
        setReportFill(style, 0xA51D38);
        style.setAlignment(
                HorizontalAlignment.CENTER
        );
        style.setVerticalAlignment(
                VerticalAlignment.CENTER
        );
        style.setWrapText(true);
        setBorders(style);

        Font font = workbook.createFont();
        font.setBold(true);
        font.setColor(
                IndexedColors.WHITE.getIndex()
        );
        font.setFontHeightInPoints((short) 11);
        style.setFont(font);

        return style;
    }

    private CellStyle createNormalStyle(
            XSSFWorkbook workbook
    ) {
        CellStyle style = workbook.createCellStyle();
        style.setVerticalAlignment(
                VerticalAlignment.CENTER
        );
        style.setAlignment(
                HorizontalAlignment.LEFT
        );
        style.setWrapText(true);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBottomBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());

        Font font = workbook.createFont();
        font.setColor(IndexedColors.GREY_80_PERCENT.getIndex());
        font.setFontHeightInPoints((short) 10);
        style.setFont(font);

        return style;
    }

    private void createTextCell(
            Row row,
            int column,
            String value,
            CellStyle style
    ) {
        Cell cell = row.createCell(column);
        cell.setCellValue(
                value == null ? "" : value
        );
        cell.setCellStyle(style);
    }

    private String buildScenarioFolderName(
            String testName
    ) {
        if (testName == null || testName.isBlank()) {
            return "";
        }

        String[] parts = testName.split("\\s*-\\s*");
        List<String> filteredParts = new ArrayList<>();

        for (String part : parts) {
            String current = part == null
                    ? ""
                    : part.trim();

            if (current.isEmpty()) {
                continue;
            }

            if (current.matches("(?i)^\\(?FAT\\)?$")) {
                continue;
            }

            filteredParts.add(current);
        }

        return normalizeFolderName(
                String.join(" - ", filteredParts)
        );
    }

    private String extractCtLabel(
            String testName
    ) {
        if (testName == null || testName.isBlank()) {
            throw new IllegalStateException(
                    "Não foi possível identificar o CT: "
                            + "o Test name (initial) está vazio."
            );
        }

        Matcher matcher = CT_PATTERN.matcher(testName);

        if (!matcher.find()) {
            throw new IllegalStateException(
                    "Não foi possível identificar o CT no cenário: "
                            + testName
            );
        }

        int mainNumber = Integer.parseInt(
                matcher.group(1)
        );

        int subNumber = Integer.parseInt(
                matcher.group(2)
        );

        return String.format(
                Locale.ROOT,
                "CT%03d.%02d",
                mainNumber,
                subNumber
        );
    }

    private int findRequiredColumn(
            Row header,
            String expectedTitle
    ) {
        int column = findColumn(
                header,
                expectedTitle
        );

        if (column >= 0) {
            return column;
        }

        throw new IllegalStateException(
                "Coluna obrigatória não encontrada: \""
                        + expectedTitle
                        + "\". A planilha deve possuir "
                        + "\"Conta\" e \"Test name (initial)\"."
        );
    }

    private int findColumn(
            Row header,
            String expectedTitle
    ) {
        if (header == null) {
            return -1;
        }

        String expected = normalizeLabel(
                expectedTitle
        );

        int lastCell = Math.max(
                header.getLastCellNum(),
                0
        );

        for (
                int columnIndex = 0;
                columnIndex < lastCell;
                columnIndex++
        ) {
            Cell cell = header.getCell(columnIndex);
            String current = formatter.formatCellValue(cell);

            if (
                    normalizeLabel(current)
                            .equals(expected)
            ) {
                return columnIndex;
            }
        }

        return -1;
    }

    private String normalizeLabel(
            String value
    ) {
        if (value == null) {
            return "";
        }

        String withoutAccents = Normalizer
                .normalize(
                        value,
                        Normalizer.Form.NFD
                )
                .replaceAll("\\p{M}", "");

        return withoutAccents
                .trim()
                .replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }

    private String normalizeAccount(
            String value
    ) {
        return value == null
                ? ""
                : value.replaceAll("\\D", "");
    }

    private String normalizeAccountForMatching(
            String value
    ) {
        String digitsOnly = normalizeAccount(value);

        if (digitsOnly.isEmpty()) {
            return "";
        }

        return digitsOnly.replaceFirst(
                "^0+(?!$)",
                ""
        );
    }

    private String normalizeFolderName(
            String value
    ) {
        if (value == null) {
            return "";
        }

        String safe = value
                .trim()
                .replaceAll(
                        "[\\\\/:*?\"<>|]",
                        "_"
                )
                .replaceAll("\\s+", " ")
                .replaceAll("[. ]+$", "");

        if (
                safe.isEmpty()
                        || ".".equals(safe)
                        || "..".equals(safe)
        ) {
            return "";
        }

        if (safe.length() > 110) {
            safe = safe
                    .substring(0, 110)
                    .trim();
        }

        return safe;
    }

    private int estimateLines(
            String value,
            int charactersPerLine
    ) {
        if (value == null || value.isBlank()) {
            return 1;
        }

        int totalLines = 0;

        for (
                String line :
                        value.split("\\R", -1)
        ) {
            int length = Math.max(
                    line.length(),
                    1
            );

            totalLines += (int) Math.ceil(
                    length
                            / (double) charactersPerLine
            );
        }

        return Math.max(
                totalLines,
                1
        );
    }

    private void setBorders(
            CellStyle style
    ) {
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);

        short borderColor =
                IndexedColors.GREY_40_PERCENT.getIndex();

        style.setTopBorderColor(borderColor);
        style.setBottomBorderColor(borderColor);
        style.setLeftBorderColor(borderColor);
        style.setRightBorderColor(borderColor);
    }

    public int getFoundAccountsCount() {
        return foundAccountKeys.size();
    }

    public int getNoScenarioAccountsCount() {
        return noScenarioAccountKeys.size();
    }


    public int getTotalExpectedAccountsCount() {
        return accountIndex.size();
    }

    public int getNotFoundAccountsCount() {
        return Math.max(
                getTotalExpectedAccountsCount()
                        - getFoundAccountsCount(),
                0
        );
    }

    public int getTotalCtCount() {
        return expectedScenariosByCt.size();
    }

    public int getFilledCtCount() {
        return filledCtLabels.size();
    }

    public int getUnfilledCtCount() {
        return Math.max(
                getTotalCtCount() - getFilledCtCount(),
                0
        );
    }

    public Path getReportPath() {
        return reportPath;
    }

    private static class PendingNoScenarioCopy {

        private final String account;
        private final Path sourcePath;
        private final int danfeCount;

        private PendingNoScenarioCopy(
                String account,
                Path sourcePath,
                int danfeCount
        ) {
            this.account = account;
            this.sourcePath = sourcePath;
            this.danfeCount = danfeCount;
        }
    }

    private static class NoScenarioRecord {

        private final String account;
        private final String pdfFileName;
        private final String originalPdfFileName;
        private final int danfeCount;

        private NoScenarioRecord(
                String account,
                String pdfFileName,
                String originalPdfFileName,
                int danfeCount
        ) {
            this.account = account == null
                    ? ""
                    : account;

            this.pdfFileName = pdfFileName == null
                    ? ""
                    : pdfFileName;

            this.originalPdfFileName = originalPdfFileName == null
                    ? ""
                    : originalPdfFileName;

            this.danfeCount = danfeCount;
        }
    }

    private static class AccountDestination {
        private final Path targetDir;
        private final String originalAccount;
        private final String testName;

        private AccountDestination(
                Path targetDir,
                String originalAccount,
                String testName
        ) {
            this.targetDir = targetDir;
            this.originalAccount = originalAccount;
            this.testName = testName;
        }
    }

    private static class PendingCopy {
        private final String testName;
        private final String account;
        private final Path sourcePath;
        private final Path targetDir;
        private final Set<String> accessKeys =
                new LinkedHashSet<>();

        private PendingCopy(
                String testName,
                String account,
                Path sourcePath,
                Path targetDir,
                Set<String> accessKeys
        ) {
            this.testName = testName;
            this.account = account;
            this.sourcePath = sourcePath;
            this.targetDir = targetDir;

            if (accessKeys != null) {
                this.accessKeys.addAll(accessKeys);
            }
        }
    }

    private static class FoundAccountRecord {
        private final String testName;
        private final String account;
        private final String pdfFileName;

        private FoundAccountRecord(
                String testName,
                String account,
                String pdfFileName
        ) {
            this.testName = testName == null
                    ? ""
                    : testName;

            this.account = account == null
                    ? ""
                    : account;

            this.pdfFileName = pdfFileName == null
                    ? ""
                    : pdfFileName;
        }
    }
}
