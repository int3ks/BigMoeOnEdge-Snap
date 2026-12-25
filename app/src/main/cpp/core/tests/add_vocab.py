# Give a tiny model written by llama.cpp's own `test-llama-archs -a <arch> -o <dir>` a vocabulary the engine can
# tokenize a prompt with (its own is a list of "tok_N"). That tool writes a random model for every architecture
# llama.cpp knows, which is how arch_gates_test and htp_stub_test are run over qwen4exp, qwen35moe, minicpm5_moe, ...
# on a llama.cpp move (build it from the full tree: tests/ is not vendored; raise its LLM_KV_EXPERT_COUNT from 2 to 8,
# or every expert is always routed). Usage: add_vocab.py in.gguf out.gguf
import sys, gguf
from gguf import GGUFReader, GGUFWriter, GGUFValueType as V
r = GGUFReader(sys.argv[1]); arch = r.fields["general.architecture"].contents()
w = GGUFWriter(sys.argv[2], arch)
n = int([t for t in r.tensors if t.name == "token_embd.weight"][0].shape[1])
for k, f in r.fields.items():
    if k == "general.architecture" or k.startswith(("GGUF.", "tokenizer.")): continue
    v, t = f.contents(), f.types[0]
    if t == V.ARRAY:
        if len(v): w.add_key_value(k, v, V.ARRAY, f.types[-1])
    else:
        w.add_key_value(k, v, t)
tok = ["<unk>", "<s>", "</s>", "\u2581"] + [chr(c) for c in range(97, 123)] + ["<0x0A>", "<0x20>"]
typ = [2, 3, 3, 1] + [1] * 26 + [6, 6]
tok += ["\u2581" + x for x in "one two three four five six seven eight nine ten".split()]; typ += [1] * 10
tok += [f"x{i}" for i in range(len(tok), n)]; typ += [1] * (n - len(typ))
w.add_tokenizer_model("llama"); w.add_token_list(tok); w.add_token_scores([0.0] * n); w.add_token_types(typ)
w.add_bos_token_id(1); w.add_eos_token_id(2); w.add_unk_token_id(0); w.add_add_bos_token(False)
for t in r.tensors: w.add_tensor(t.name, t.data, raw_dtype=t.tensor_type)
w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
