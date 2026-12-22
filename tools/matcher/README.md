# matcher

Groups the same donghua across Anichin, DonghuaFast and DonghuaWorld (rule H) and writes `matches.json`
for the Dongziv plugin (contract: `.brain/contracts/matches.md` in the home folder).

Run manually from a network that can reach Anichin (it answers GitHub runners with HTTP 403):

```bash
pip install -r requirements.txt
python -m unittest test_rules          # precision must stay 1.0 on the ground truth
python main.py --out out/matches.json --previous <current matches.json>
```

Then commit only `matches.json` to branch `data` (the plugin reads
`https://raw.githubusercontent.com/etziv/zivstream-ext/data/matches.json`, cached 6 h on the phone).
