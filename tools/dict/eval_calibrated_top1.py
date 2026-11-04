import csv, collections, math, random
import torch, torch.nn as nn

DATA = r"C:\apps\dsh_workspace\pinyin-ime\engine\build\calibration-data.csv"
NF, HID = 6, 32

def load():
    g = collections.defaultdict(list)
    with open(DATA, encoding="utf-8") as f:
        for r in csv.DictReader(f):
            g[int(r["sample"])].append(r)
    return [x for x in g.values() if sum(1 for r in x if int(r["correct"]) == 1) == 1]

def main():
    groups = load(); random.seed(20261104); random.shuffle(groups)
    k = int(len(groups)*0.7); train, test = groups[:k], groups[k:]
    prior = collections.defaultdict(lambda:[0,0])
    for g in train:
        for i,r in enumerate(g):
            prior[i][1]+=1
            if int(r["correct"])==1: prior[i][0]+=1
    pr = {i:(h+1)/(t+2) for i,(h,t) in prior.items()}
    def feats(rows):
        out=[]
        for i,r in enumerate(rows):
            out.append([math.log(max(float(r["logProb"]),1e-9)), math.log(1+max(int(r["wordFreq"]),0)),
                        float(int(r["len"])), float(i), float(int(r["contextLen"])), pr.get(i,0.01)])
        return torch.tensor(out,dtype=torch.float32)
    td=[(feats(g), next(i for i,r in enumerate(g) if int(r["correct"])==1)) for g in train]
    sd=[(feats(g), next(i for i,r in enumerate(g) if int(r["correct"])==1)) for g in test]
    allf=torch.cat([f for f,_ in td]); mean=allf.mean(0); std=allf.std(0).clamp(min=1e-6)
    norm=lambda x:(x-mean)/std
    class M(nn.Module):
        def __init__(s):
            super().__init__(); s.n=nn.Sequential(nn.Linear(NF,HID),nn.ReLU(),nn.Linear(HID,1))
        def forward(s,x): return s.n(x).squeeze(-1)
    m=M(); opt=torch.optim.Adam(m.parameters(),lr=3e-3)
    for e in range(40):
        for f,t in td:
            loss=torch.nn.functional.cross_entropy(m(norm(f)).unsqueeze(0),torch.tensor([t]))
            opt.zero_grad(); loss.backward(); opt.step()

    # 口径 A：决策头自己的选择（可能重排）
    # 口径 B：只给"列表第 0 个"打校准分，不重排
    for label in ("A 决策头自选", "B 只给列表第 0 个打分"):
        hits=0; conf=0.0; buckets=[[] for _ in range(10)]
        for f,t in sd:
            with torch.no_grad():
                p=torch.softmax(m(norm(f)),dim=0)
            if label.startswith("A"):
                idx=int(torch.argmax(p)); c=float(p[idx]); ok=(idx==t)
            else:
                idx=0; c=float(p[0]); ok=(t==0)
            hits+=ok; conf+=c
            buckets[min(9,int(c*10))].append((c,ok))
        acc=hits/len(sd); avg=conf/len(sd); ece=0.0
        for b in buckets:
            if not b: continue
            ba=sum(1 for _,h in b if h)/len(b); bc=sum(c for c,_ in b)/len(b)
            ece += len(b)/len(sd)*abs(ba-bc)
        print("%s：准确率 %.1f%%  平均置信度 %.1f%%  ECE %.4f" % (label, acc*100, avg*100, ece))

    # 口径 B 下，高置信度自动上屏
    for th in (0.90, 0.95, 0.99):
        accept=0; bad=0
        for f,t in sd:
            with torch.no_grad():
                c=float(torch.softmax(m(norm(f)),dim=0)[0])
            if c>=th:
                accept+=1; bad += (t!=0)
        print("  阈值 %.2f：自动接受 %d 条（%.1f%%），错 %d 条（%.1f%%）"
              % (th, accept, 100.0*accept/len(sd), bad, 100.0*bad/max(accept,1)))

main()
