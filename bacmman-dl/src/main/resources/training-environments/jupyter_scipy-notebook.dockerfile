# Python environment equivalent to the docker image quay.io/jupyter/scipy-notebook (jupyter docker stacks), used when the
# data analysis notebooks run without docker. JupyterLab's version is set from the tag of the image (lab-<version>).
# Packages: those of the images base-notebook, minimal-notebook and scipy-notebook (conda packages, pip names)
FROM python:3.12
RUN pip install notebook jupyterhub nbclassic ipykernel
RUN pip install altair beautifulsoup4 bokeh bottleneck cloudpickle cython dask dill h5py ipympl ipywidgets jupyterlab-git matplotlib numba numexpr openpyxl pandas patsy protobuf tables scikit-image scikit-learn scipy seaborn sqlalchemy statsmodels sympy widgetsnbextension xlrd
