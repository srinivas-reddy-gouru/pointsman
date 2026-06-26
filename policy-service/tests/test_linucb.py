"""Tests for LinUCBSampler and BanditRegistry LinUCB integration."""
from __future__ import annotations

import tempfile

import numpy as np
import pytest

from policy_service.bandits.linucb import D, FEATURE_NAMES, LinUCBSampler
from policy_service.bandits.registry import BanditRegistry
from policy_service.bandits.store import BanditStore


# ── Helpers ───────────────────────────────────────────────────────────────────


def make_x(task: str, log_len: float = 5.5) -> np.ndarray:
    x = np.zeros(D, dtype=np.float64)
    x[0] = log_len
    task_idx = {"code": 1, "summarize": 2, "extract": 3, "chat": 4}
    if task in task_idx:
        x[task_idx[task]] = 1.0
    return x


# ── LinUCBSampler unit tests ──────────────────────────────────────────────────


class TestLinUCBSampler:
    def test_cold_start_selects_from_candidates(self):
        sampler = LinUCBSampler(arms=["openai:gpt-4o", "anthropic:claude-3"])
        x = make_x("chat")
        choice, probs, _ = sampler.sample(["openai:gpt-4o", "anthropic:claude-3"], x)
        assert choice in ["openai:gpt-4o", "anthropic:claude-3"]
        assert abs(sum(probs.values()) - 1.0) < 1e-6

    def test_probabilities_always_sum_to_one(self):
        sampler = LinUCBSampler(arms=["a", "b", "c"])
        for task in ["code", "summarize", "extract", "chat"]:
            x = make_x(task)
            _, probs, _ = sampler.sample(["a", "b", "c"], x)
            assert abs(sum(probs.values()) - 1.0) < 1e-6

    def test_converges_to_higher_reward_arm(self):
        sampler = LinUCBSampler(arms=["good", "bad"], alpha=0.1)
        x = make_x("chat")
        for _ in range(60):
            sampler.update("good", x, 1.0)
            sampler.update("bad", x, 0.0)

        choice, _, _ = sampler.sample(["good", "bad"], x)
        assert choice == "good"

    def test_feature_sensitive_routing(self):
        """Arm A wins on code requests; arm B wins on chat requests."""
        sampler = LinUCBSampler(arms=["arm_a", "arm_b"], alpha=0.05)
        x_code = make_x("code")
        x_chat = make_x("chat")

        for _ in range(50):
            sampler.update("arm_a", x_code, 1.0)
            sampler.update("arm_b", x_code, 0.0)
        for _ in range(50):
            sampler.update("arm_a", x_chat, 0.0)
            sampler.update("arm_b", x_chat, 1.0)

        code_choice, _, _ = sampler.sample(["arm_a", "arm_b"], x_code)
        chat_choice, _, _ = sampler.sample(["arm_a", "arm_b"], x_chat)
        assert code_choice == "arm_a", "arm_a should win on code after training"
        assert chat_choice == "arm_b", "arm_b should win on chat after training"

    def test_unknown_arm_initialised_on_demand(self):
        sampler = LinUCBSampler(arms=["known"])
        x = make_x("chat")
        choice, probs, _ = sampler.sample(["known", "new_arm"], x)
        assert choice in ["known", "new_arm"]
        assert "new_arm" in probs

    def test_single_candidate(self):
        sampler = LinUCBSampler(arms=["only"])
        x = make_x("chat")
        choice, probs, _ = sampler.sample(["only"], x)
        assert choice == "only"
        assert abs(probs["only"] - 1.0) < 1e-6

    def test_state_get_set_roundtrip(self):
        sampler = LinUCBSampler(arms=["arm_a"])
        x = make_x("code")
        sampler.update("arm_a", x, 0.8)

        A, b = sampler.get_state("arm_a")

        new_sampler = LinUCBSampler(arms=[])
        new_sampler.set_state("arm_a", A, b)

        A2, b2 = new_sampler.get_state("arm_a")
        np.testing.assert_array_almost_equal(A, A2)
        np.testing.assert_array_almost_equal(b, b2)

    def test_exploration_flag_when_ucb_overrides_greedy(self):
        # Force exploration: train arm_a to be greedy-best but make arm_b very uncertain
        # by giving arm_a many updates (small uncertainty) and arm_b none (large uncertainty).
        sampler = LinUCBSampler(arms=["arm_a", "arm_b"], alpha=5.0)
        x = make_x("chat")
        for _ in range(100):
            sampler.update("arm_a", x, 0.5)
        # arm_b has identity A → large uncertainty → may be chosen despite lower exploit score
        _, _, is_exploration = sampler.sample(["arm_a", "arm_b"], x)
        # With alpha=5.0 and arm_b unexplored, the UCB bonus should cause exploration
        assert is_exploration  # arm_b (uncertain) beats arm_a (certain)

    def test_feature_names_constant_matches_d(self):
        assert len(FEATURE_NAMES) == D


# ── Persistence integration ───────────────────────────────────────────────────


class TestLinUCBPersistence:
    def test_state_survives_store_reload(self):
        with tempfile.NamedTemporaryFile(suffix=".db", delete=False) as f:
            db_path = f.name

        store = BanditStore(db_path)
        A_orig = np.eye(D, dtype=np.float64) * 3.0
        b_orig = np.ones(D, dtype=np.float64) * 0.7
        store.save_linucb_arm("t1:code", "openai:gpt-4o", A_orig, b_orig)

        state = store.load_linucb_all()
        assert "t1:code" in state
        A_loaded, b_loaded = state["t1:code"]["openai:gpt-4o"]
        np.testing.assert_array_almost_equal(A_orig, A_loaded)
        np.testing.assert_array_almost_equal(b_orig, b_loaded)


# ── BanditRegistry integration ────────────────────────────────────────────────


class TestBanditRegistry:
    def test_decide_returns_four_values(self):
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name)
            choice, probs, explore, x = reg.decide(
                tenant="t1", task_type="chat",
                candidates=["arm_a", "arm_b"],
                context={"log_prompt_length": 5.5, "is_code": 0.0,
                         "is_summarize": 0.0, "is_extract": 0.0, "is_chat": 1.0},
            )
            assert choice in ["arm_a", "arm_b"]
            assert abs(sum(probs.values()) - 1.0) < 1e-6
            assert x.shape == (D,)

    def test_reward_updates_after_decide(self):
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name)
            ctx = {"log_prompt_length": 5.5, "is_code": 1.0,
                   "is_summarize": 0.0, "is_extract": 0.0, "is_chat": 0.0}
            choice, _, _, x = reg.decide("t1", "code", ["arm_a", "arm_b"], ctx)
            reg.register_decision("d1", "t1", "code", choice, x)
            # Should not raise
            reg.update("d1", reward=0.9, latency_ms=300, cost_usd=0.001, quality_score=None)

    def test_unknown_decision_id_drops_silently(self):
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name)
            # Should not raise — just log a warning
            reg.update("nonexistent", reward=0.5, latency_ms=100, cost_usd=0.0, quality_score=None)

    def test_context_none_falls_back_to_task_type(self):
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name)
            choice, _, _, x = reg.decide("t1", "code", ["arm_a", "arm_b"], context=None)
            assert choice in ["arm_a", "arm_b"]
            # is_code should be inferred from task_type
            assert x[1] == 1.0   # is_code
            assert x[4] == 0.0   # is_chat

    # ── TTL eviction ──────────────────────────────────────────────────────────

    def test_stale_pending_evicted_after_ttl(self):
        import time
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name, pending_ttl_secs=0.05)
            ctx = {"log_prompt_length": 5.5, "is_code": 0.0,
                   "is_summarize": 0.0, "is_extract": 0.0, "is_chat": 1.0}
            _, _, _, x = reg.decide("t1", "chat", ["arm_a"], ctx)
            reg.register_decision("d_stale", "t1", "chat", "arm_a", x)
            assert "d_stale" in reg._pending

            time.sleep(0.1)  # wait for TTL to expire

            evicted = reg.evict_stale_pending()
            assert evicted == 1
            assert "d_stale" not in reg._pending

    def test_recent_pending_not_evicted(self):
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name, pending_ttl_secs=30)
            ctx = {"log_prompt_length": 5.5, "is_code": 0.0,
                   "is_summarize": 0.0, "is_extract": 0.0, "is_chat": 1.0}
            _, _, _, x = reg.decide("t1", "chat", ["arm_a"], ctx)
            reg.register_decision("d_fresh", "t1", "chat", "arm_a", x)

            evicted = reg.evict_stale_pending()
            assert evicted == 0
            assert "d_fresh" in reg._pending

    def test_eviction_does_not_affect_non_stale_entries(self):
        import time
        with tempfile.NamedTemporaryFile(suffix=".db") as f:
            reg = BanditRegistry(db_path=f.name, pending_ttl_secs=0.05)
            ctx = {"log_prompt_length": 5.5, "is_code": 0.0,
                   "is_summarize": 0.0, "is_extract": 0.0, "is_chat": 1.0}
            _, _, _, x = reg.decide("t1", "chat", ["arm_a"], ctx)

            reg.register_decision("d_old", "t1", "chat", "arm_a", x)
            time.sleep(0.1)  # old entry expires
            reg.register_decision("d_new", "t1", "chat", "arm_a", x)  # fresh entry

            evicted = reg.evict_stale_pending()
            assert evicted == 1
            assert "d_old" not in reg._pending
            assert "d_new" in reg._pending  # untouched
