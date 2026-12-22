# matcher

Groups the same donghua across Anichin, DonghuaFast and DonghuaWorld (rule H) and writes `matches.json`
for the Dongziv plugin (contract: `.brain/contracts/matches.md` in the home folder).

Run manually from a network that can reach Anichin (it answers GitHub runners with HTTP 403):

```bash
pip install -r requirements.txt
python -m unittest test_rules          # precision must stay 1.0 on the ground truth
python main.py --out out/matches.json --previous <current matches.json>
```

`--cache .cache/raw` keeps every fetched page (gitignored) so a second run reads them instead of the sites;
`--save-records <dir>` also writes the crawled records (with each site's metadata block and episode air dates).
Requests are spaced at least 1 s apart per host.

`labels.tsv` holds hand-checked pairs of differently titled DonghuaFast / DonghuaWorld and Anichin entries
(SAME, DIFF, UNSURE with the evidence); `test_rules.Labels` keeps every DIFF pair apart and the found SAME pairs grouped.

Then commit only `matches.json` to branch `data` (the plugin reads
`https://raw.githubusercontent.com/etziv/zivstream-ext/data/matches.json`, cached 6 h on the phone).
