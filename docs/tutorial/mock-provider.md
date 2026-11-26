# Evaluate with simulated providers

The accepted 24-hour qualification used simulated providers, including synchronous and streaming workloads. That evidence is summarized in [release status](../release-status.md).

The private development harness is not part of the public deployment bundle. An installation does not include its benchmark runner or the historical `demo-learning.sh` walkthrough. Do not copy commands that require a development checkout.

For your own isolated evaluation, install the [release deployment](README.md), register a compatible test provider through the [provider configuration workflow](../how-to/add-a-provider-and-a-model.md), and restrict test keys to its models. Do not put production credentials or user data in a simulated-provider environment.

A fixture can establish request handling, streaming and accounting behavior for its inputs. It cannot demonstrate real-model answer quality, savings, provider invoice accuracy or your production capacity. Cost-only and balanced Thompson bandit routing are stable and opt-in; this status does not establish a general savings or answer-quality benefit.
