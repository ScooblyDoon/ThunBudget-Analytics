# Offline merchant catalogue

## Bundled starter data

The initial `merchant_catalog.json` is a curated alias list shipped in the APK. It includes common federal brands and a starter set of names used in Krasnoyarsk. It canonicalizes names and proposes a broad category; it is not a complete list of branches, addresses, transport services or every business in the region.

Regional names were checked against:
- Official Krasny Yar Group information about Krasny Yar and Baton: https://www.krasyar.ru/about/
- Official Komandor customer information and its store formats: https://sm-komandor.ru/customers/
- NGS24 regional retail overview, including Komandor, Krasny Yar, Baton and Russian Razgulyayka: https://ngs24.ru/text/business/2024/10/06/74177009/
- Official Gubernskie Apteki locations: https://gubernskieapteki.ru/apteki/
- Krasnoyarsk pharmacy network listing including Gubernskie Apteki, Apteka ot sklada, Pion-farma and Zhivika: https://socialnye-apteki.ru/filial/krasnoyarsk/map/5

## OpenStreetMap expansion

The repo includes `tools/build_krasnoyarsk_osm_merchant_catalog.py` to create a compact alias catalogue from an Overpass JSON extract already filtered to Krasnoyarsk Krai relation 190090. The raw regional PBF is not bundled: the Geofabrik Siberian Federal District extract is hundreds of megabytes, while the app only needs normalized names, aliases and category tags.

When OSM-derived data is added, generated output must preserve OpenStreetMap attribution and ODbL share-alike terms:
- https://www.openstreetmap.org/copyright
- https://www.geofabrik.de/data/download.html

The current asset is a maintained seed and is **not** an OSM extract. The importer adds OSM attribution and the ODbL licence metadata only when it processes an actual OSM extract.
