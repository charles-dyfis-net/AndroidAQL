{ python3Packages }:

python3Packages.buildPythonApplication {
  pname = "airslice-beacon";
  version = "0.1.0";
  pyproject = true;
  src = ../fixture;

  build-system = [ python3Packages.setuptools ];
  dependencies = [ python3Packages.bumble ];

  checkPhase = ''
    runHook preCheck
    python -m unittest discover -s tests
    runHook postCheck
  '';
}
