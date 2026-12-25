# Give a tiny test model a random MTP (NextN) head: its last block copied to one more, plus the head's own tensors.
# The drafts are nonsense, so nearly all are rejected - which is what the gate needs: with MTP on, the answer must be
# the same as without it, through draft, verify and rollback. Usage: add_mtp.py in.gguf out.gguf
import sys, numpy as np, gguf
from gguf import GGUFReader, GGUFWriter, GGUFValueType as V
r = GGUFReader(sys.argv[1]); arch = r.fields["general.architecture"].contents()
w = GGUFWriter(sys.argv[2], arch)
n = int(r.fields[arch + ".block_count"].contents())
n_embd = int(r.fields[arch + ".embedding_length"].contents())
for k, f in r.fields.items():
    if k.startswith("GGUF.") or k in ("general.architecture", arch + ".nextn_predict_layers"): continue
    v, t = f.contents(), f.types[0]
    if k == arch + ".block_count": v = n + 1
    if t == V.ARRAY:
        if not len(v): continue
        if k.startswith(arch + ".") and len(v) == n: v = list(v) + [v[-1]]  # one value per block
        w.add_key_value(k, v, V.ARRAY, f.types[-1])
    else:
        w.add_key_value(k, v, t)
w.add_uint32(arch + ".nextn_predict_layers", 1)
rng = np.random.default_rng(7)
for t in r.tensors:
    w.add_tensor(t.name, t.data, raw_dtype=t.tensor_type)
last = f"blk.{n-1}."
for t in r.tensors:
    if t.name.startswith(last): w.add_tensor(f"blk.{n}." + t.name[len(last):], t.data, raw_dtype=t.tensor_type)
p = f"blk.{n}.nextn."
hc = 1
if arch == "qwen4exp":  # its head reads every hyper-connection stream
    hc = int([t for t in r.tensors if t.name == "output_hc_norm.weight"][0].shape[1])
    for t in r.tensors:
        if t.name.startswith("output_hc_"): w.add_tensor(p + "hc_head_" + t.name[len("output_hc_"):], t.data, raw_dtype=t.tensor_type)
w.add_tensor(p + "eh_proj.weight", (rng.standard_normal((n_embd, 2 * n_embd)) * 0.05).astype(np.float32))
w.add_tensor(p + "hnorm.weight", np.ones(hc * n_embd, dtype=np.float32))
for x in ("enorm",) if arch == "qwen4exp" else ("enorm", "shared_head_norm"): w.add_tensor(p + x + ".weight", np.ones(n_embd, dtype=np.float32))
w.write_header_to_file(); w.write_kv_data_to_file(); w.write_tensors_to_file(); w.close()
