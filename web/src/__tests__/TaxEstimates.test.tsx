import { render, screen, fireEvent, waitFor } from "@testing-library/react";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { describe, expect, it, vi } from "vitest";

const { getComprehensiveTaxEstimate } = vi.hoisted(() => ({
  getComprehensiveTaxEstimate: vi.fn(async (_tok: string | null, params: { taxYear?: string; jurisdiction?: string }) => {
    if (params.jurisdiction === "sg") {
      return {
        status: "incomplete_or_unsupported",
        jurisdiction: "sg",
        taxYear: params.taxYear ?? "2025-26",
        periodStart: "2025-04-06",
        periodEnd: "2026-04-05",
        rulesetVersion: "uk-hmrc-2025-26.v1",
        roundingPolicy: "HMRC whole-pound favorable/half-down",
        disclaimer: "Indicative UK HMRC ruleset estimate only.",
        assumptions: [],
        missingOrUnsupportedReasons: [
          "Unsupported tax jurisdiction 'sg': Kanzen M4 tax rulesets cover UK only.",
        ],
        incomeTax: null,
        dividendTax: null,
        nationalInsurance: null,
        capitalGainsTax: null,
        corporationTax: null,
        totalPersonalTaxAndNiMinor: 0,
        totalEstimatedLiabilityMinor: 0,
      };
    }
    const is2627 = params.taxYear === "2026-27";
    return {
      status: "complete",
      jurisdiction: "uk",
      taxYear: params.taxYear ?? "2025-26",
      periodStart: is2627 ? "2026-04-06" : "2025-04-06",
      periodEnd: is2627 ? "2027-04-05" : "2026-04-05",
      rulesetVersion: is2627 ? "uk-hmrc-2026-27.v1" : "uk-hmrc-2025-26.v1",
      roundingPolicy: "HMRC whole-pound favorable/half-down",
      disclaimer: "Indicative UK HMRC ruleset estimate only — not professional tax advice and never submitted to HMRC.",
      assumptions: ["Personal Allowance tapers £1 per £2 over £100,000."],
      missingOrUnsupportedReasons: [],
      incomeTax: {
        grossNonSavingsMinor: 11000000,
        effectivePersonalAllowanceMinor: 757000,
        personalAllowanceTaperedMinor: 500000,
        taxableNonSavingsMinor: 10243000,
        totalIncomeTaxMinor: 3343200,
        bands: [],
      },
      dividendTax: {
        grossDividendsMinor: 2500000,
        shelteredByPersonalAllowanceMinor: 0,
        dividendAllowanceUsedMinor: 50000,
        taxableDividendsMinor: 2450000,
        totalDividendTaxMinor: is2627 ? 381624 : 332624,
        fromPortfolioDistributionsMinor: 2500000,
        bands: [],
      },
      nationalInsurance: {
        employmentEarningsMinor: 11000000,
        selfEmploymentProfitsMinor: 0,
        class1Minor: 421060,
        class4Minor: 0,
        totalNiMinor: 421060,
        bands: [],
      },
      capitalGainsTax: {
        realizedGainsMinor: 800000,
        realizedLossesMinor: 0,
        netGainsBeforeExemptionMinor: 800000,
        annualExemptUsedMinor: 300000,
        taxableGainsMinor: 500000,
        totalCgtMinor: 120000,
        disposalCount: 2,
        bands: [],
      },
      corporationTax: {
        taxableProfitsMinor: 10000000,
        associatedCompanies: 0,
        effectiveLowerLimitMinor: 5000000,
        effectiveUpperLimitMinor: 25000000,
        marginalReliefMinor: 225000,
        totalCorporationTaxMinor: 2275000,
        effectiveRatePct: 22.75,
        rateRegime: "marginal_relief",
      },
      totalPersonalTaxAndNiMinor: 4216884,
      totalEstimatedLiabilityMinor: 6491884,
    };
  }),
}));

vi.mock("../services/tax", () => ({ getComprehensiveTaxEstimate }));

import { TaxEstimatesPanel } from "../features/wealth/TaxEstimatesPanel";

const renderTaxPanel = () =>
  render(
    <QueryClientProvider client={new QueryClient()}>
      <TaxEstimatesPanel token="t" entity="e1" />
    </QueryClientProvider>,
  );

describe("TaxEstimatesPanel (#33)", () => {
  it("renders UK Income Tax (with PA taper), Dividend Tax, NI, FIFO CGT, and Corporation Tax marginal relief", async () => {
    renderTaxPanel();
    expect(await screen.findByTestId("tax-income-val")).toHaveTextContent("£33,432");
    expect(screen.getByText(/tapered −£5,000/)).toBeInTheDocument();
    expect(screen.getByTestId("tax-dividend-val")).toHaveTextContent("£3,326");
    expect(screen.getByTestId("tax-ni-val")).toHaveTextContent("£4,211");
    expect(screen.getByTestId("tax-cgt-val")).toHaveTextContent("£1,200");
    expect(screen.getByTestId("tax-corp-val")).toHaveTextContent("£22,750");
    expect(screen.getByText("uk-hmrc-2025-26.v1")).toBeInTheDocument();
    expect(screen.getByText("HMRC whole-pound favorable/half-down")).toBeInTheDocument();
  });

  it("switches selectable UK tax year to 2026-27 and surfaces incomplete_or_unsupported for non-UK jurisdictions", async () => {
    renderTaxPanel();
    await screen.findByTestId("tax-income-val");

    fireEvent.change(screen.getByLabelText("UK tax year"), { target: { value: "2026-27" } });
    await waitFor(() => expect(screen.getByText("uk-hmrc-2026-27.v1")).toBeInTheDocument());
    expect(screen.getByTestId("tax-dividend-val")).toHaveTextContent("£3,816");

    fireEvent.change(screen.getByLabelText("Tax jurisdiction"), { target: { value: "sg" } });
    expect(await screen.findByTestId("tax-incomplete-banner")).toHaveTextContent(
      "Unsupported tax jurisdiction 'sg'",
    );
  });
});
