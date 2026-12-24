package com.akinachan.hcereader;

import android.app.Activity;
import android.graphics.Typeface;
import android.nfc.NfcAdapter;
import android.nfc.NfcManager;
import android.nfc.Tag;
import android.nfc.tech.IsoDep;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final byte[] SELECT_PPSE = hex("00A404000E325041592E5359532E444446303100");
    private static final String[] KNOWN_PAYMENT_AIDS = {
            "A0000000031010", // Visa
            "A0000000041010", // Mastercard
            "A0000000651010", // JCB
            "A0000001523010", // Discover
            "A0000003241010", // Discover
            "A0000000250104"  // Amex
    };

    private NfcAdapter nfcAdapter;
    private TextView statusView;
    private TextView logView;
    private ScrollView scrollView;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private EditText amountEdit;
    private Spinner currencySpinner;
    private Spinner scenarioSpinner;
    private Spinner pacingSpinner;
    private EditText pacingEdit;
    private boolean updatingPacingEdit = false;
    private static final String[] TEST_SCENARIOS = {
            "Normal (approve)",
            "Full flow (force READ + GAC)",
            "Stage demo (hold each stage)",
            "Declined (simulated AAC)",
            "Incomplete (abort before GPO)",
            "Terminal timeout (hold 8s, then drop)",
            "Not completed (no APDU)"
    };
    private static final int SCENARIO_NORMAL = 0;
    private static final int SCENARIO_FULL_FLOW = 1;
    private static final int SCENARIO_STAGE_DEMO = 2;
    private static final int SCENARIO_DECLINED = 3;
    private static final int SCENARIO_INCOMPLETE = 4;
    private static final int SCENARIO_TIMEOUT = 5;
    private static final int SCENARIO_NO_APDU = 6;
    private static final String[] TEST_PACINGS = {
            "Fast (real terminal)",
            "Normal (200ms/step)",
            "Slow (700ms/step)",
            "Stage demo (2s/step)",
            "Very slow (4s/step)"
    };
    private static final long[] TEST_PACING_DELAYS_MS = {0L, 200L, 700L, 2000L, 4000L};
    private static final String TEST_MARKER_DECLINE = "WHTESTD1";
    private static final String TEST_MARKER_STAGE = "WHTESTD2";
    private volatile String configuredAmount = "0.01";
    private volatile Currency configuredCurrency = CURRENCIES[0];
    private volatile int configuredScenario = SCENARIO_NORMAL;
    private volatile int sessionScenario = SCENARIO_NORMAL;
    private volatile long configuredPacingMs = 0L;
    private volatile long sessionPacingMs = 0L;
    private volatile long sessionAmountMinor = 1L;
    private volatile Currency sessionCurrency = CURRENCIES[0];

    private final NfcAdapter.ReaderCallback readerCallback = this::onTagDiscovered;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());

        NfcManager nfcManager = (NfcManager) getSystemService(NFC_SERVICE);
        nfcAdapter = nfcManager == null ? null : nfcManager.getDefaultAdapter();

        if (nfcAdapter == null) {
            statusView.setText("NFC not available on this device");
        }
        appendLog("Listener started. Waiting for an ISO-DEP HCE tag...");
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nfcAdapter == null) return;
        if (!nfcAdapter.isEnabled()) {
            statusView.setText("NFC is disabled — enable NFC in Settings");
            appendLog("NFC is disabled");
            return;
        }
        Bundle extras = new Bundle();
        extras.putInt(NfcAdapter.EXTRA_READER_PRESENCE_CHECK_DELAY, 500);
        int flags = NfcAdapter.FLAG_READER_NFC_A
                | NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK
                | NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS;
        nfcAdapter.enableReaderMode(this, readerCallback, flags, extras);
        statusView.setText("Reader active — hold the other phone's back against this phone");
        appendLog("Reader mode enabled");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (nfcAdapter != null) {
            nfcAdapter.disableReaderMode(this);
        }
        statusView.setText("Reader paused");
    }

    private View buildUi() {
        int pad = dp(20);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        root.setFitsSystemWindows(true);
        root.setBackgroundColor(0xFF101418);

        TextView title = new TextView(this);
        title.setText("MiPay HCE Reader");
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextColor(0xFF8AB4F8);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = dp(8);
        root.addView(statusView, statusLp);

        LinearLayout amountRow = new LinearLayout(this);
        amountRow.setOrientation(LinearLayout.HORIZONTAL);
        amountRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams amountRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        amountRowLp.topMargin = dp(12);

        TextView amountLabel = new TextView(this);
        amountLabel.setText("Amount");
        amountLabel.setTextColor(0xFFFFFFFF);
        amountLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        amountRow.addView(amountLabel);

        amountEdit = new EditText(this);
        amountEdit.setText(configuredAmount);
        amountEdit.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        amountEdit.setTextColor(0xFFFFFFFF);
        amountEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        amountEdit.setSelectAllOnFocus(true);
        amountEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                configuredAmount = s == null ? "" : s.toString();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        LinearLayout.LayoutParams amountLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        amountLp.leftMargin = dp(12);
        amountRow.addView(amountEdit, amountLp);
        root.addView(amountRow, amountRowLp);

        LinearLayout currencyRow = new LinearLayout(this);
        currencyRow.setOrientation(LinearLayout.HORIZONTAL);
        currencyRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams currencyRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        currencyRowLp.topMargin = dp(8);

        TextView currencyLabel = new TextView(this);
        currencyLabel.setText("Currency");
        currencyLabel.setTextColor(0xFFFFFFFF);
        currencyLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        currencyRow.addView(currencyLabel);

        currencySpinner = new Spinner(this);
        ArrayAdapter<Currency> currencyAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, CURRENCIES);
        currencyAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        currencySpinner.setAdapter(currencyAdapter);
        currencySpinner.setSelection(0);
        currencySpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < CURRENCIES.length) {
                    configuredCurrency = CURRENCIES[position];
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams currencyLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        currencyLp.leftMargin = dp(12);
        currencyRow.addView(currencySpinner, currencyLp);
        root.addView(currencyRow, currencyRowLp);

        LinearLayout scenarioRow = new LinearLayout(this);
        scenarioRow.setOrientation(LinearLayout.HORIZONTAL);
        scenarioRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams scenarioRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scenarioRowLp.topMargin = dp(8);

        TextView scenarioLabel = new TextView(this);
        scenarioLabel.setText("Test scenario");
        scenarioLabel.setTextColor(0xFFFFFFFF);
        scenarioLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        scenarioRow.addView(scenarioLabel);

        scenarioSpinner = new Spinner(this);
        ArrayAdapter<String> scenarioAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, TEST_SCENARIOS);
        scenarioAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        scenarioSpinner.setAdapter(scenarioAdapter);
        scenarioSpinner.setSelection(SCENARIO_NORMAL);
        scenarioSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < TEST_SCENARIOS.length) {
                    configuredScenario = position;
                    if (position == SCENARIO_STAGE_DEMO && configuredPacingMs == 0L
                            && pacingSpinner != null) {
                        pacingSpinner.setSelection(3);
                        configuredPacingMs = TEST_PACING_DELAYS_MS[3];
                        updatePacingEditFromConfig();
                    }
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams scenarioLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        scenarioLp.leftMargin = dp(12);
        scenarioRow.addView(scenarioSpinner, scenarioLp);
        root.addView(scenarioRow, scenarioRowLp);

        LinearLayout pacingRow = new LinearLayout(this);
        pacingRow.setOrientation(LinearLayout.HORIZONTAL);
        pacingRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams pacingRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pacingRowLp.topMargin = dp(8);

        TextView pacingLabel = new TextView(this);
        pacingLabel.setText("Pacing");
        pacingLabel.setTextColor(0xFFFFFFFF);
        pacingLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        pacingRow.addView(pacingLabel);

        pacingSpinner = new Spinner(this);
        ArrayAdapter<String> pacingAdapter = new ArrayAdapter<>(
                this, android.R.layout.simple_spinner_item, TEST_PACINGS);
        pacingAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        pacingSpinner.setAdapter(pacingAdapter);
        pacingSpinner.setSelection(0);
        pacingSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < TEST_PACING_DELAYS_MS.length) {
                    configuredPacingMs = TEST_PACING_DELAYS_MS[position];
                    updatePacingEditFromConfig();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        LinearLayout.LayoutParams pacingLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pacingLp.leftMargin = dp(12);
        pacingRow.addView(pacingSpinner, pacingLp);

        pacingEdit = new EditText(this);
        pacingEdit.setText("0");
        pacingEdit.setHint("ms");
        pacingEdit.setInputType(InputType.TYPE_CLASS_NUMBER);
        pacingEdit.setTextColor(0xFFFFFFFF);
        pacingEdit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        pacingEdit.setSelectAllOnFocus(true);
        pacingEdit.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (updatingPacingEdit) return;
                String raw = s == null ? "" : s.toString().trim();
                if (raw.isEmpty()) {
                    configuredPacingMs = 0L;
                    return;
                }
                try {
                    configuredPacingMs = Math.max(0L, Math.min(20000L, Long.parseLong(raw)));
                } catch (NumberFormatException ignored) {
                }
            }
        });
        LinearLayout.LayoutParams pacingEditLp = new LinearLayout.LayoutParams(
                dp(82), ViewGroup.LayoutParams.WRAP_CONTENT);
        pacingEditLp.leftMargin = dp(8);
        pacingRow.addView(pacingEdit, pacingEditLp);
        root.addView(pacingRow, pacingRowLp);

        TextView txNote = new TextView(this);
        txNote.setText("Emulates 9F02 amount, 5F2A currency and 5F36 exponent in DOL data. "
                + "Test scenarios inject markers (9F1E), abort/stall the APDU flow, or force full "
                + "READ + GENERATE AC. Stage demo holds each stage; custom step delay overrides pacing.");
        txNote.setTextColor(0xFF8A8F98);
        txNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(4);
        root.addView(txNote, noteLp);

        Button clear = new Button(this);
        clear.setText("CLEAR LOG");
        clear.setOnClickListener(v -> {
            logView.setText("");
            appendLog("Log cleared");
        });
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearLp.topMargin = dp(8);
        root.addView(clear, clearLp);

        scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(0xFF1A2026);
        scrollView.setPadding(dp(12), dp(12), dp(12), dp(12));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(12);

        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(0xFFE0E0E0);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logView.setTextIsSelectable(true);
        scrollView.addView(logView);

        root.addView(scrollView, scrollLp);
        root.setFocusableInTouchMode(true);
        root.requestFocus();
        return root;
    }

    private void updatePacingEditFromConfig() {
        if (pacingEdit == null) return;
        updatingPacingEdit = true;
        pacingEdit.setText(String.valueOf(configuredPacingMs));
        updatingPacingEdit = false;
    }

    private void onTagDiscovered(Tag tag) {
        appendLog("=== Tag discovered ===");
        appendLog("UID: " + hex(tag.getId()));

        Currency currency = configuredCurrency;
        String amountRaw = configuredAmount;
        long amountMinor = parseAmountMinor(amountRaw, currency.exponent);
        if (amountMinor < 0) {
            appendLog("Invalid amount '" + amountRaw + "' for " + currency.code
                    + " (max 999999999999 minor units)");
            return;
        }
        sessionCurrency = currency;
        sessionAmountMinor = amountMinor;
        sessionScenario = configuredScenario;
        sessionPacingMs = configuredPacingMs;
        appendLog("Emulating " + currency.code + " " + amountRaw + " (minor=" + amountMinor
                + ", exp=" + currency.exponent + ", numeric=" + currency.numeric + ")");
        appendLog("Scenario: " + TEST_SCENARIOS[Math.max(0,
                Math.min(sessionScenario, TEST_SCENARIOS.length - 1))]);
        if (sessionPacingMs > 0) {
            appendLog("Pacing: " + sessionPacingMs + "ms between steps");
        }

        IsoDep isoDep = IsoDep.get(tag);
        if (isoDep == null) {
            appendLog("Tag does NOT support IsoDep / ISO 14443-4");
            return;
        }

        try {
            isoDep.connect();
            isoDep.setTimeout(5000);

            if (sessionScenario == SCENARIO_NO_APDU) {
                appendLog("Simulating pull-away: closing without sending any APDU");
                return;
            }

            // 1. SELECT PPSE
            pace("SELECT PPSE");
            byte[] ppseResponse = transceive(isoDep, SELECT_PPSE);
            logApdu("SELECT PPSE", ppseResponse);
            if (!isSuccess(ppseResponse)) {
                appendLog("PPSE failed");
                return;
            }

            List<byte[]> aids = parseAids(ppseResponse);
            appendLog("PPSE AIDs: " + aids.size());
            for (byte[] aid : aids) {
                appendLog("  " + hex(aid));
            }
            if (aids.isEmpty()) return;

            byte[] selectedAid = choosePaymentAid(aids);
            appendLog("Using AID: " + hex(selectedAid));

            // 2. SELECT AID
            pace("SELECT AID");
            byte[] selectResponse = transceive(isoDep, buildSelectAid(selectedAid));
            logApdu("SELECT AID", selectResponse);
            if (!isSuccess(selectResponse)) {
                appendLog("SELECT AID failed");
                return;
            }

            byte[] pdol = findTlv(selectResponse, 0, selectResponse.length, 0x9F38);
            appendLog("PDOL: " + (pdol == null ? "(none)" : hex(pdol)));

            if (sessionScenario == SCENARIO_INCOMPLETE) {
                appendLog("Simulating incomplete tap: aborting before GPO");
                return;
            }
            if (sessionScenario == SCENARIO_TIMEOUT) {
                appendLog("Simulating terminal timeout: holding field 8s, then dropping connection");
                try {
                    Thread.sleep(8000);
                } catch (InterruptedException ignored) {
                }
                return;
            }
            if (sessionScenario == SCENARIO_DECLINED) {
                appendLog("Declined marker " + TEST_MARKER_DECLINE + " will be sent in 9F1E");
            }
            if (sessionScenario == SCENARIO_STAGE_DEMO) {
                appendLog("Stage demo marker " + TEST_MARKER_STAGE
                        + " will defer outcomes so each stage can be held");
            }

            // 3. GET PROCESSING OPTIONS
            pace("GPO");
            byte[] gpoData = buildDolData(pdol, null);
            byte[] gpoResponse = transceive(isoDep, buildGpo(gpoData));
            logApdu("GPO(" + hex(gpoData) + ")", gpoResponse);
            if (!isSuccess(gpoResponse)) {
                appendLog("GPO failed");
                return;
            }

            byte[] aip = findTlv(gpoResponse, 0, gpoResponse.length, 0x82);
            byte[] afl = findTlv(gpoResponse, 0, gpoResponse.length, 0x94);
            if ((aip == null || afl == null) && gpoResponse.length > 4 && (gpoResponse[0] & 0xFF) == 0x80) {
                int len = gpoResponse[1] & 0xFF;
                if (gpoResponse.length >= len + 4) {
                    aip = new byte[]{gpoResponse[2], gpoResponse[3]};
                    afl = new byte[len - 2];
                    System.arraycopy(gpoResponse, 4, afl, 0, afl.length);
                }
            }
            appendLog("AIP: " + hex(aip));
            appendLog("AFL: " + hex(afl));

            byte[] gpoCid = findTlv(gpoResponse, 0, gpoResponse.length, 0x9F27);
            byte[] gpoAc = findTlv(gpoResponse, 0, gpoResponse.length, 0x9F26);
            byte[] gpoAtc = findTlv(gpoResponse, 0, gpoResponse.length, 0x9F36);
            byte[] gpoIad = findTlv(gpoResponse, 0, gpoResponse.length, 0x9F10);
            if (gpoCid != null) {
                appendLog("GPO CID: " + hex(gpoCid) + " ATC: " + hex(gpoAtc));
                appendLog("GPO AC: " + hex(gpoAc));
                appendLog("GPO IAD: " + hex(gpoIad));
            }

            // 4. READ RECORDS from AFL
            byte[] cdol1 = null;
            byte[] cdol2 = null;
            if (afl != null && afl.length >= 4) {
                for (int p = 0; p + 3 < afl.length; p += 4) {
                    int sfi = (afl[p] & 0xF8) >> 3;
                    int first = afl[p + 1] & 0xFF;
                    int last = afl[p + 2] & 0xFF;
                    if (sfi == 0 || first == 0 || last == 0) continue;
                    for (int rec = first; rec <= last && rec <= 20; rec++) {
                        pace("READ sfi=" + sfi + " rec=" + rec);
                        byte[] rr = transceive(isoDep, buildReadRecord(rec, sfi));
                        logApdu("READ sfi=" + sfi + " rec=" + rec, rr);
                        if (isSuccess(rr)) {
                            if (cdol1 == null) cdol1 = findTlv(rr, 0, rr.length, 0x8C);
                            if (cdol2 == null) cdol2 = findTlv(rr, 0, rr.length, 0x8D);
                        }
                    }
                }
            }
            appendLog("CDOL1: " + (cdol1 == null ? "(none)" : hex(cdol1)));
            appendLog("CDOL2: " + (cdol2 == null ? "(none)" : hex(cdol2)));

            boolean forceFullFlow = sessionScenario == SCENARIO_FULL_FLOW
                    || sessionScenario == SCENARIO_STAGE_DEMO;
            if (forceFullFlow && gpoCid != null) {
                appendLog("GPO contained CID; forcing full flow READ + GENERATE AC anyway");
            }
            if (!forceFullFlow && gpoCid != null) {
                appendLog("Cryptogram already in GPO response; skipping GENERATE AC");
            } else if (!forceFullFlow && cdol1 == null) {
                appendLog("No CDOL1 and no CID in GPO response; skipping GENERATE AC");
            } else {
                // 5. GENERATE AC (ARQC, online request)
                byte[] gacDol = cdol1 != null ? cdol1 : new byte[0];
                if (gacDol.length == 0) {
                    appendLog("No CDOL1; sending GENERATE AC with empty data");
                }
                byte[] acData = buildDolData(gacDol, aip);
                pace("GENERATE AC (ARQC)");
                byte[] arqcResponse = transceive(isoDep, buildGac(0x80, acData));
                logApdu("GAC ARQC", arqcResponse);
                byte[] cid = findTlv(arqcResponse, 0, arqcResponse.length, 0x9F27);
                byte[] atc = findTlv(arqcResponse, 0, arqcResponse.length, 0x9F36);
                byte[] ac = findTlv(arqcResponse, 0, arqcResponse.length, 0x9F26);
                byte[] iad = findTlv(arqcResponse, 0, arqcResponse.length, 0x9F10);
                appendLog("CID: " + hex(cid) + " ATC: " + hex(atc));
                appendLog("AC: " + hex(ac));
                appendLog("IAD: " + hex(iad));

                if (isSuccess(arqcResponse)) {
                    // 6. Simulated issuer approval -> second GENERATE AC (TC)
                    byte[] cdolForFinal = cdol2 != null ? cdol2 : gacDol;
                    byte[] finalData = buildDolData(cdolForFinal, aip);
                    pace("GENERATE AC (TC)");
                    byte[] tcResponse = transceive(isoDep, buildGac(0x40, finalData));
                    logApdu("GAC TC (simulated approval)", tcResponse);
                    appendLog("CID: " + hex(findTlv(tcResponse, 0, tcResponse.length, 0x9F27))
                            + " ATC: " + hex(findTlv(tcResponse, 0, tcResponse.length, 0x9F36)));
                    appendLog("AC: " + hex(findTlv(tcResponse, 0, tcResponse.length, 0x9F26)));
                }
            }
        } catch (Throwable t) {
            appendLog("Error: " + t);
        } finally {
            try {
                isoDep.close();
            } catch (Throwable ignored) {
            }
            appendLog("=== Session closed ===");
        }
    }

    private void pace(String label) {
        long ms = sessionPacingMs;
        if (ms <= 0) return;
        appendLog("Pacing " + ms + "ms before " + label);
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    private void logApdu(String label, byte[] response) {
        appendLog(label + " -> " + hex(response));
        appendLog("  SW: " + describeSw(response));
    }

    private static byte[] transceive(IsoDep isoDep, byte[] apdu) throws IOException {
        byte[] response = isoDep.transceive(apdu);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int guard = 0;
        while (response != null && response.length >= 2 && guard++ < 8) {
            int sw1 = response[response.length - 2] & 0xFF;
            int sw2 = response[response.length - 1] & 0xFF;
            if (sw1 == 0x61) {
                out.write(response, 0, response.length - 2);
                response = isoDep.transceive(new byte[]{
                        0x00, (byte) 0xC0, 0x00, 0x00, (byte) sw2
                });
                continue;
            }
            out.write(response, 0, response.length);
            break;
        }
        return out.toByteArray();
    }

    private void appendLog(String message) {
        final String line = timeFormat.format(new Date()) + "  " + message + "\n";
        runOnUiThread(() -> {
            logView.append(line);
            scrollView.post(() -> scrollView.fullScroll(View.FOCUS_DOWN));
        });
    }

    private static boolean isSuccess(byte[] response) {
        if (response == null || response.length < 2) return false;
        int sw1 = response[response.length - 2] & 0xFF;
        int sw2 = response[response.length - 1] & 0xFF;
        return sw1 == 0x90 && sw2 == 0x00;
    }

    private static String describeSw(byte[] response) {
        if (response == null || response.length < 2) return "no status word";
        int sw1 = response[response.length - 2] & 0xFF;
        int sw2 = response[response.length - 1] & 0xFF;
        int sw = (sw1 << 8) | sw2;
        if (sw == 0x9000) return "9000 OK";
        if (sw1 == 0x61) return String.format(Locale.US, "%04X OK (more data: %d bytes)", sw, sw2);
        if (sw == 0x6A82) return "6A82 not found";
        if (sw == 0x6985) return "6985 conditions not satisfied";
        if (sw == 0x6F00) return "6F00 unknown error";
        return String.format(Locale.US, "%04X", sw);
    }

    private static byte[] choosePaymentAid(List<byte[]> aids) {
        for (String known : KNOWN_PAYMENT_AIDS) {
            for (byte[] aid : aids) {
                if (hex(aid).equals(known)) return aid;
            }
        }
        return aids.get(0);
    }

    private static byte[] buildSelectAid(byte[] aid) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x00);
        out.write(0xA4);
        out.write(0x04);
        out.write(0x00);
        out.write(aid.length & 0xFF);
        out.write(aid, 0, aid.length);
        out.write(0x00);
        return out.toByteArray();
    }

    private static byte[] buildGpo(byte[] pdolData) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x80);
        out.write(0xA8);
        out.write(0x00);
        out.write(0x00);
        out.write((pdolData.length + 2) & 0xFF);
        out.write(0x83);
        out.write(pdolData.length & 0xFF);
        out.write(pdolData, 0, pdolData.length);
        out.write(0x00);
        return out.toByteArray();
    }

    private static byte[] buildReadRecord(int record, int sfi) {
        int p2 = ((sfi & 0x1F) << 3) | 0x04;
        return new byte[]{
                0x00, (byte) 0xB2, (byte) record, (byte) p2, 0x00
        };
    }

    private static byte[] buildGac(int p1, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x80);
        out.write(0xAE);
        out.write(p1 & 0xFF);
        out.write(0x00);
        out.write(data.length & 0xFF);
        out.write(data, 0, data.length);
        out.write(0x00);
        return out.toByteArray();
    }

    private byte[] buildDolData(byte[] dol, byte[] aip) {
        if (dol == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        while (i < dol.length) {
            int tag = dol[i++] & 0xFF;
            if ((tag & 0x1F) == 0x1F) {
                if (i >= dol.length) break;
                tag = (tag << 8) | (dol[i++] & 0xFF);
            }
            if (i >= dol.length) break;
            int len = dol[i++] & 0xFF;
            byte[] value = dolValue(tag, len, aip);
            out.write(value, 0, Math.min(len, value.length));
        }
        return out.toByteArray();
    }

    private byte[] dolValue(int tag, int len, byte[] aip) {
        byte[] v;
        switch (tag) {
            case 0x9F02: v = bcdNumber(sessionAmountMinor, 6); break; // transaction amount
            case 0x9F03: v = hex("000000000000"); break; // amount other
            case 0x9F1A: v = hex("0300"); break;         // terminal country (Greece)
            case 0x5F2A: v = bcdNumber(sessionCurrency.numeric, 2); break; // currency code
            case 0x5F36: v = new byte[]{(byte) sessionCurrency.exponent}; break; // currency exponent
            case 0x9F33: v = hex("E0F8C8"); break;       // terminal capabilities
            case 0x9F35: v = hex("22"); break;           // terminal type
            case 0x9F40: v = hex("F000F0A001"); break;   // additional terminal caps
            case 0x9F09: v = hex("0001"); break;         // app version
            case 0x9F41: v = len >= 4 ? hex("00000001") : hex("0001"); break;
            case 0x9F37: v = hex("11223344"); break;     // unpredictable number
            case 0x9F66: v = hex("36000000"); break;     // TTQ
            case 0x9F1E: v = ascii(sessionScenario == SCENARIO_DECLINED
                    ? TEST_MARKER_DECLINE
                    : (sessionScenario == SCENARIO_STAGE_DEMO ? TEST_MARKER_STAGE : "12345678")); break; // IFD serial
            case 0x9F4E: v = ascii("TEST READER"); break; // merchant name
            case 0x9F15: v = hex("5999"); break;         // MCC
            case 0x9F16: v = ascii("TEST MERCHANT01"); break;
            case 0x9F34: v = hex("000000"); break;       // CVM results
            case 0x9F21: v = ascii(new SimpleDateFormat("HHmmss", Locale.US).format(new Date())); break; // time
            case 0x9A: v = ascii(new SimpleDateFormat("yyMMdd", Locale.US).format(new Date())); break; // date
            case 0x9F39: v = hex("07"); break;           // POS entry mode
            case 0x9C: v = hex("00"); break;             // transaction type: purchase
            case 0x95: v = hex("0000000000"); break;     // TVR
            case 0x8A: v = ascii("00"); break;           // auth response code: approved
            case 0x82: v = aip != null ? aip : new byte[0]; break;
            default: v = new byte[0]; break;
        }
        return fit(v, len, tag == 0x9F4E || tag == 0x9F16 || tag == 0x9F1E);
    }

    private static long parseAmountMinor(String raw, int exponent) {
        try {
            if (raw == null) return -1;
            String normalized = raw.trim().replace(',', '.');
            if (normalized.isEmpty()) return -1;
            BigDecimal value = new BigDecimal(normalized);
            if (value.signum() <= 0) return -1;
            BigDecimal minor = value.movePointRight(exponent).setScale(0, RoundingMode.HALF_UP);
            long amount = minor.longValueExact();
            if (amount <= 0 || amount > 999_999_999_999L) return -1;
            return amount;
        } catch (Exception e) {
            return -1;
        }
    }

    private static byte[] bcdNumber(long value, int bytes) {
        byte[] out = new byte[bytes];
        long v = Math.abs(value);
        for (int i = bytes - 1; i >= 0; i--) {
            int lo = (int) (v % 10);
            v /= 10;
            int hi = (int) (v % 10);
            v /= 10;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static byte[] fit(byte[] src, int len, boolean padSpaces) {
        byte[] out = new byte[len];
        if (padSpaces) {
            java.util.Arrays.fill(out, (byte) ' ');
        }
        System.arraycopy(src, 0, out, 0, Math.min(src.length, len));
        return out;
    }

    private static byte[] ascii(String s) {
        byte[] out = new byte[s.length()];
        for (int i = 0; i < s.length(); i++) out[i] = (byte) s.charAt(i);
        return out;
    }

    private static byte[] findTlv(byte[] data, int offset, int length, int wantedTag) {
        if (data == null) return null;
        int end = Math.min(data.length, offset + length);
        int i = offset;
        while (i < end) {
            int tag = data[i++] & 0xFF;
            if ((tag & 0x1F) == 0x1F) {
                if (i >= end) return null;
                tag = (tag << 8) | (data[i++] & 0xFF);
            }
            if (i >= end) return null;
            int l = data[i++] & 0xFF;
            int vlen;
            if ((l & 0x80) == 0) {
                vlen = l;
            } else {
                int n = l & 0x7F;
                if (n == 0 || n > 3 || i + n > end) return null;
                vlen = 0;
                for (int k = 0; k < n; k++) {
                    vlen = (vlen << 8) | (data[i++] & 0xFF);
                }
            }
            if (vlen < 0 || i + vlen > end) return null;
            if (tag == wantedTag) {
                byte[] out = new byte[vlen];
                System.arraycopy(data, i, out, 0, vlen);
                return out;
            }
            if ((tag & 0x20) != 0) {
                byte[] nested = findTlv(data, i, vlen, wantedTag);
                if (nested != null) return nested;
            }
            i += vlen;
        }
        return null;
    }

    private static List<byte[]> parseAids(byte[] data) {
        List<byte[]> aids = new ArrayList<>();
        parseAidsTlv(data, 0, data.length, aids);
        return aids;
    }

    private static void parseAidsTlv(byte[] data, int offset, int length, List<byte[]> out) {
        int end = Math.min(data.length, offset + length);
        int i = offset;
        while (i < end) {
            int tag = data[i++] & 0xFF;
            if ((tag & 0x1F) == 0x1F) {
                int b;
                do {
                    if (i >= end) return;
                    b = data[i++] & 0xFF;
                } while ((b & 0x80) != 0);
            }
            if (i >= end) return;
            int l = data[i++] & 0xFF;
            int vlen;
            if ((l & 0x80) == 0) {
                vlen = l;
            } else {
                int n = l & 0x7F;
                if (n == 0 || n > 3 || i + n > end) return;
                vlen = 0;
                for (int k = 0; k < n; k++) {
                    vlen = (vlen << 8) | (data[i++] & 0xFF);
                }
            }
            if (vlen < 0 || i + vlen > end) return;
            if (tag == 0x4F) {
                byte[] aid = new byte[vlen];
                System.arraycopy(data, i, aid, 0, vlen);
                out.add(aid);
            } else if ((tag & 0x20) != 0) {
                parseAidsTlv(data, i, vlen, out);
            }
            i += vlen;
        }
    }

    private static byte[] hex(String s) {
        String clean = s.replace(" ", "").replace("\n", "");
        int len = clean.length();
        byte[] result = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            result[i / 2] = (byte) ((Character.digit(clean.charAt(i), 16) << 4)
                    | Character.digit(clean.charAt(i + 1), 16));
        }
        return result;
    }

    private static String hex(byte[] data) {
        if (data == null || data.length == 0) return "(empty)";
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02X", b & 0xFF));
        }
        return sb.toString();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static final class Currency {
        final String code;
        final int numeric;
        final String symbol;
        final int exponent;

        Currency(String code, int numeric, String symbol, int exponent) {
            this.code = code;
            this.numeric = numeric;
            this.symbol = symbol;
            this.exponent = exponent;
        }

        @Override
        public String toString() {
            return code + " · " + symbol + " (" + String.format(Locale.US, "%03d", numeric)
                    + ", exp " + exponent + ")";
        }
    }

    private static final Currency[] CURRENCIES = new Currency[]{
            new Currency("EUR", 978, "€", 2),
            new Currency("USD", 840, "$", 2),
            new Currency("GBP", 826, "£", 2),
            new Currency("RON", 946, "lei", 2),
            new Currency("CHF", 756, "CHF", 2),
            new Currency("PLN", 985, "zł", 2),
            new Currency("HUF", 348, "Ft", 2),
            new Currency("CZK", 203, "Kč", 2),
            new Currency("JPY", 392, "¥", 0),
            new Currency("CNY", 156, "¥", 2),
            new Currency("CAD", 124, "CA$", 2),
            new Currency("AUD", 36, "A$", 2),
            new Currency("NZD", 554, "NZ$", 2),
            new Currency("SEK", 752, "kr", 2),
            new Currency("NOK", 578, "kr", 2),
            new Currency("DKK", 208, "kr", 2),
            new Currency("ISK", 352, "kr", 0),
            new Currency("TRY", 949, "₺", 2),
            new Currency("UAH", 980, "₴", 2),
            new Currency("BGN", 975, "лв", 2),
            new Currency("RSD", 941, "din", 2),
            new Currency("BAM", 977, "KM", 2),
            new Currency("MKD", 807, "ден", 2),
            new Currency("MDL", 498, "L", 2),
            new Currency("GEL", 981, "₾", 2),
            new Currency("RUB", 643, "₽", 2),
            new Currency("INR", 356, "₹", 2),
            new Currency("BRL", 986, "R$", 2),
            new Currency("MXN", 484, "MX$", 2),
            new Currency("ARS", 32, "$", 2),
            new Currency("CLP", 152, "$", 0),
            new Currency("COP", 170, "$", 2),
            new Currency("PEN", 604, "S/", 2),
            new Currency("ZAR", 710, "R", 2),
            new Currency("AED", 784, "د.إ", 2),
            new Currency("SAR", 682, "﷼", 2),
            new Currency("QAR", 634, "ر.ق", 2),
            new Currency("KWD", 414, "د.ك", 3),
            new Currency("BHD", 48, "BD", 3),
            new Currency("OMR", 512, "ر.ع.", 3),
            new Currency("JOD", 400, "JD", 3),
            new Currency("ILS", 376, "₪", 2),
            new Currency("EGP", 818, "E£", 2),
            new Currency("NGN", 566, "₦", 2),
            new Currency("KES", 404, "KSh", 2),
            new Currency("MAD", 504, "DH", 2),
            new Currency("TND", 788, "DT", 3),
            new Currency("KRW", 410, "₩", 0),
            new Currency("TWD", 901, "NT$", 2),
            new Currency("HKD", 344, "HK$", 2),
            new Currency("SGD", 702, "S$", 2),
            new Currency("MYR", 458, "RM", 2),
            new Currency("THB", 764, "฿", 2),
            new Currency("IDR", 360, "Rp", 2),
            new Currency("PHP", 608, "₱", 2),
            new Currency("VND", 704, "₫", 0),
            new Currency("KZT", 398, "₸", 2),
            new Currency("LKR", 144, "Rs", 2),
            new Currency("PKR", 586, "Rs", 2),
            new Currency("BDT", 50, "Tk", 2),
            new Currency("NPR", 524, "Rs", 2)
    };
}
