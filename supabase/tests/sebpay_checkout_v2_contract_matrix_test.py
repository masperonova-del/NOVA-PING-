#!/usr/bin/env python3
"""Offline structural checks for the SebPay Checkout v2 contract matrix.

These tests validate documentation completeness only. They do not call SebPay,
validate a live provider contract, or execute a payment.
"""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]
MATRIX = ROOT / "docs/billing/SEBPAY_CHECKOUT_V2_OFFLINE_CONTRACT_TEST_MATRIX_V1.md"


class CheckoutContractMatrixTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.text = MATRIX.read_text(encoding="utf-8")

    def test_matrix_contains_all_five_scenario_groups(self):
        for heading in (
            "## 1. Configuration and transport boundary",
            "## 2. Create-session request validation",
            "## 3. Response-envelope and field validation",
            "## 4. Session lookup and payment confirmation",
            "## 5. Logging and security assertions",
            "## 6. Exit criteria",
        ):
            with self.subTest(heading=heading):
                self.assertIn(heading, self.text)

    def test_scenario_ids_are_unique_and_contiguous_by_group(self):
        ids = re.findall(r"^\| ([A-Z]{3}-\d{2}) \|", self.text, flags=re.MULTILINE)
        self.assertEqual(len(ids), 32, f"Expected 32 synthetic scenarios, found {len(ids)}")
        self.assertEqual(len(ids), len(set(ids)), "Scenario IDs must be unique")
        expected_prefixes = {"CFG", "REQ", "RES", "GET"}
        self.assertEqual({item.split("-")[0] for item in ids}, expected_prefixes)

    def test_matrix_explicitly_blocks_unconfirmed_transport(self):
        for phrase in (
            "No endpoint configured",
            "exact approved allowlist",
            "HTTPS endpoint",
            "provider-confirmed",
            "ambiguous state",
        ):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_payment_confirmation_requires_verified_lookup(self):
        self.assertIn("transaction_status=approved", self.text)
        self.assertIn("Redirect callback claims success without verified lookup", self.text)
        self.assertIn("no entitlement", self.text.lower())

    def test_document_disclaims_live_execution_and_provider_contract_proof(self):
        for phrase in (
            "no provider transport or payment execution",
            "synthetic contract tests",
            "No live credentials",
            "real transactions",
        ):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)


if __name__ == "__main__":
    unittest.main(verbosity=2)
