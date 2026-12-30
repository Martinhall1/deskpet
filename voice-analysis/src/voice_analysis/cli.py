from __future__ import annotations

import argparse
import json
import os
import platform
import sys
from pathlib import Path

from .asr import MODELS, run_asr
from .common import default_output, project_root, write_json
from .compare import build_comparison
from .inventory import build_inventory
from .quality import run_quality
from .vad import run_vad


def environment(output: Path) -> None:
    import importlib
    import importlib.util
    import subprocess
    report = {
        "python": sys.version, "executable": sys.executable, "platform": platform.platform(),
        "packages": {}, "gpu_query": "", "torch": {},
    }
    for name in ("numpy", "scipy", "soundfile", "librosa", "funasr", "modelscope", "silero_vad", "df", "faster_whisper"):
        spec = importlib.util.find_spec(name)
        if spec:
            try:
                module = importlib.import_module(name)
                report["packages"][name] = getattr(module, "__version__", "installed")
            except Exception as exc:
                report["packages"][name] = f"import_error: {exc}"
        else:
            report["packages"][name] = "missing"
    try:
        report["gpu_query"] = subprocess.check_output([
            "nvidia-smi", "--query-gpu=name,driver_version,memory.total,memory.free", "--format=csv,noheader"
        ], text=True, encoding="utf-8").strip()
    except Exception as exc:
        report["gpu_query"] = f"unavailable: {exc}"
    try:
        import torch
        report["torch"] = {"version": torch.__version__, "cuda_available": torch.cuda.is_available(),
                           "cuda_version": torch.version.cuda, "cudnn_version": torch.backends.cudnn.version()}
        if torch.cuda.is_available():
            report["torch"].update(device_name=torch.cuda.get_device_name(0),
                                   capability=torch.cuda.get_device_capability(0),
                                   memory_total_mib=round(torch.cuda.get_device_properties(0).total_memory / 1048576, 2))
            x = torch.randn((4096, 4096), device="cuda")
            y = x @ x
            torch.cuda.synchronize()
            report["torch"]["cuda_compute_smoke"] = bool(torch.isfinite(y).all().item())
            del x, y
    except Exception as exc:
        report["torch"] = {"error": f"{type(exc).__name__}: {exc}"}
    write_json(output / "environment.json", report)
    print(json.dumps(report, ensure_ascii=False, indent=2))


def main() -> None:
    parser = argparse.ArgumentParser(prog="deskpet-voice", description="DeskPet离线语音资产、质量、VAD与中文ASR分析")
    parser.add_argument("--output", type=Path, default=default_output())
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("env")
    inv = commands.add_parser("inventory")
    inv.add_argument("roots", nargs="*", type=Path)
    inv.add_argument("--turn-inventory", type=Path)
    inv.add_argument("--workers", type=int, default=4)
    paired = commands.add_parser("paired-quality")
    paired.add_argument("--workers", type=int, default=4)
    quality = commands.add_parser("quality")
    quality.add_argument("--inventory", type=Path)
    quality.add_argument("--workers", type=int, default=4)
    quality.add_argument("--limit", type=int, default=0)
    vad = commands.add_parser("vad")
    vad.add_argument("--inventory", type=Path)
    vad.add_argument("--threshold", type=float, default=0.35)
    vad.add_argument("--device", default="cpu")
    vad.add_argument("--limit", type=int, default=0)
    experiment = commands.add_parser("experiment")
    experiment.add_argument("--selection", type=Path)
    experiment.add_argument("--deep-filter", action="store_true")
    physical = commands.add_parser("physical-eval")
    physical.add_argument("--device", default="cuda:0")
    commands.add_parser("report")
    commands.add_parser("evidence")
    commands.add_parser("ab-report")
    commands.add_parser("timeline")
    commands.add_parser("deep-review")
    deep_experiment = commands.add_parser("deep-experiment")
    deep_experiment.add_argument("--device", default="cuda:0")
    deep_experiment.add_argument("--per-source-per-level", type=int, default=8)
    deep_experiment.add_argument("--deep-filter", action="store_true")
    commands.add_parser("deep-plots")
    commands.add_parser("deep-package")
    compare = commands.add_parser("compare")
    compare.add_argument("--max-regression", type=int, default=100)
    serve = commands.add_parser("serve")
    serve.add_argument("--port", type=int, default=8765)
    plots = commands.add_parser("plots")
    plots.add_argument("--limit", type=int, default=12)
    benchmark = commands.add_parser("benchmark")
    benchmark.add_argument("--inventory", type=Path)
    benchmark.add_argument("--models", default="sensevoice,paraformer")
    benchmark.add_argument("--device", default="cuda:0")
    benchmark.add_argument("--items", type=int, default=32)
    asr = commands.add_parser("asr")
    asr.add_argument("--inventory", type=Path)
    asr.add_argument("--models", default="sensevoice,paraformer")
    asr.add_argument("--device", default="cuda:0")
    asr.add_argument("--roles", default="raw,proc_attempted_upload,recorder_original")
    asr.add_argument("--limit", type=int, default=0)
    asr.add_argument("--batch-size-s", type=int, default=60)
    asr.add_argument("--include-derived", action="store_true")
    asr.add_argument("--include-test", action="store_true")
    asr.add_argument("--no-retry-failed", action="store_true")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    inventory_csv = getattr(args, "inventory", None) or output / "asset_inventory.csv"
    if args.command == "env":
        environment(output)
    elif args.command == "inventory":
        roots = args.roots or [project_root().parent / "22-手机宠物-data", project_root() / "tools" / "output"]
        data_root = project_root().parent / "22-手机宠物-data"
        _, summary = build_inventory(roots, output, data_root, args.turn_inventory, args.workers)
        print(json.dumps(summary, ensure_ascii=False, indent=2))
    elif args.command == "paired-quality":
        from .paired import run_paired_quality
        run_paired_quality(output, args.workers)
    elif args.command == "quality":
        run_quality(inventory_csv, output, args.workers, args.limit)
    elif args.command == "vad":
        run_vad(inventory_csv, output, args.threshold, args.device, args.limit)
    elif args.command == "experiment":
        from .preprocess import generate_variants
        generate_variants(args.selection or output / "regression_set.csv", output / "ab", args.deep_filter)
    elif args.command == "physical-eval":
        from .physical import run_physical_eval
        run_physical_eval(output, args.device)
    elif args.command == "report":
        from .report import generate_report
        generate_report(output)
    elif args.command == "evidence":
        from .evidence import run_evidence
        run_evidence(output)
    elif args.command == "ab-report":
        from .ab_report import run_ab_report
        run_ab_report(output)
    elif args.command == "timeline":
        from .timeline import run_timeline
        run_timeline(output)
    elif args.command == "deep-review":
        from .deep_review import run_deep_review
        run_deep_review(output)
    elif args.command == "deep-experiment":
        from .deep_experiment import run_deep_experiment
        run_deep_experiment(output, args.device, args.per_source_per_level, args.deep_filter)
    elif args.command == "deep-plots":
        from .deep_plots import run_deep_plots
        run_deep_plots(output)
    elif args.command == "deep-package":
        from .deep_package import run_deep_package
        run_deep_package(output)
    elif args.command == "compare":
        build_comparison(output, args.max_regression)
    elif args.command == "serve":
        from .web import serve
        serve(output, port=args.port)
    elif args.command == "plots":
        from .plots import plot_examples
        plot_examples(output, args.limit)
    elif args.command == "benchmark":
        from .benchmark import run_benchmark
        run_benchmark(inventory_csv, output, [x.strip() for x in args.models.split(",") if x.strip()],
                      args.device, args.items)
    elif args.command == "asr":
        names = [x.strip() for x in args.models.split(",") if x.strip()]
        unknown = set(names) - set(MODELS)
        if unknown:
            parser.error(f"未知模型: {sorted(unknown)}")
        run_asr(inventory_csv, output, names, args.device, {x.strip() for x in args.roles.split(",")},
                args.limit, args.batch_size_s, args.include_derived, not args.no_retry_failed, not args.include_test)


if __name__ == "__main__":
    main()
